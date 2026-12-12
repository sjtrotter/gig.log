package cloud.trotter.log.gig.core.data.log

import android.content.ContextWrapper
import android.util.Log
import cloud.trotter.log.gig.core.pipeline.SensitiveTextMarkers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLog
import java.io.File
import org.junit.Assert.assertThrows
import java.io.IOException
import java.io.FileFilter

/**
 * #364 — log lines must land in submission order (single-writer channel).
 * #551 — two-sink split: the DEBUG firehose vs a PII-safe INFO+ shareable sink, with a
 * FAIL-CLOSED scrub AT the sink (not call-site trust). These tests are the "tested" half of
 * Principle 7's "fail-closed and tested" gate.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LogRepositoryTest {

    private fun logDir() =
        RuntimeEnvironment.getApplication().let { it.getExternalFilesDir(null) ?: it.filesDir }

    private fun firehose() = File(logDir(), "app.log")
    private fun shareable() = File(logDir(), "shareable.log")

    /** Real production scrubber — one marker SSOT, exactly what `:app` DI binds. */
    private val realScrubber = LogScrubber { SensitiveTextMarkers.findMarker(it) }

    @Test
    fun `internal fallback moves legacy rotations and writes new rotations under internal logs`() = runTest {
        val internal = RuntimeEnvironment.getApplication().filesDir
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getExternalFilesDir(type: String?): File? = null
        }
        val legacy = File(internal, "app_log_rotated_20260101_000000.log").apply { writeText("legacy") }
        val externalLegacy = File(logDir(), "app_log_rotated_external.log").apply { writeText("external") }
        val payload = "x".repeat(2_500_000)
        File(internal, "app.log").writeText(payload)
        val repo = LogRepository(context, StandardTestDispatcher(testScheduler), realScrubber)
        repo.appendLog("after rotation\n")
        advanceUntilIdle()

        val rotations = File(internal, "logs")
        assertFalse(legacy.exists())
        assertEquals("legacy", File(rotations, legacy.name).readText())
        assertTrue(rotations.listFiles().orEmpty().any { it.readText() == payload })
        assertTrue(File(internal, "app.log").readText().contains("after rotation"))
        assertTrue("only the active root is scanned", externalLegacy.exists())
    }

    @Test
    fun `failed legacy renames delete disposable files and warn once even without new log lines`() = runTest {
        val rotations = File(logDir(), "logs").also { it.mkdirs() }
        val legacy = (1..2).map { index ->
            File(logDir(), "app_log_rotated_blocked_$index.log").apply {
                writeText("private debug contents")
                // A nonempty destination directory makes renameTo fail deterministically.
                File(rotations, name).mkdirs()
                File(File(rotations, name), "blocker").writeText("blocker")
            }
        }
        ShadowLog.clear()
        LogRepository(RuntimeEnvironment.getApplication(), StandardTestDispatcher(testScheduler), realScrubber)
        advanceUntilIdle()

        assertTrue(legacy.none { it.exists() })
        val warnings = ShadowLog.getLogsForTag("LogRepository").filter { it.type == Log.WARN }
        assertEquals(1, warnings.size)
        assertFalse(warnings.single().msg.contains("private debug contents"))
    }

    @Test
    fun `a failed move and deletion are retried on the next initialization`() = runTest {
        val root = logDir()
        val legacy = File(root, "app_log_rotated_retry.log").apply { writeText("legacy") }
        var writable = false
        var deleteAttempts = 0
        val failingFile = object : File(legacy.path) {
            override fun renameTo(dest: File): Boolean = writable && super.renameTo(dest)
            override fun delete(): Boolean {
                deleteAttempts++
                return writable && super.delete()
            }
        }
        val activeRoot = object : File(root.path) {
            override fun listFiles(filter: FileFilter?): Array<File>? =
                if (failingFile.exists() && (filter == null || filter.accept(failingFile))) arrayOf(failingFile) else emptyArray()
        }
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getExternalFilesDir(type: String?): File = activeRoot
        }
        LogRepository(context, StandardTestDispatcher(testScheduler), realScrubber)
        advanceUntilIdle()
        assertTrue(legacy.exists())
        assertEquals(1, deleteAttempts)

        writable = true
        LogRepository(context, StandardTestDispatcher(testScheduler), realScrubber)
        advanceUntilIdle()
        assertFalse(legacy.exists())
        assertEquals("legacy", File(File(root, "logs"), legacy.name).readText())
    }

    @Test
    fun `legacy and new rotations live in the excluded logs directory and are pruned there`() = runTest {
        val legacy = File(logDir(), "app_log_rotated_20260101_000000.log")
        legacy.writeText("legacy\n")
        val rotations = File(logDir(), "logs").also { it.mkdirs() }
        repeat(50) { index ->
            File(rotations, "app_log_rotated_old_$index.log").apply {
                writeText("old\n")
                setLastModified(1_000L + index)
            }
        }
        val payload = "x".repeat(2_500_000)
        firehose().writeText(payload)
        val repo = LogRepository(
            RuntimeEnvironment.getApplication(), StandardTestDispatcher(testScheduler), realScrubber,
        )
        repo.appendLog("after rotation\n")
        advanceUntilIdle()

        assertFalse("legacy root rotations must move out of backup", legacy.exists())
        assertEquals("legacy\n", File(rotations, legacy.name).readText())
        val files = requireNotNull(rotations.listFiles())
        assertEquals(50, files.size)
        assertTrue("new rotation contains the previous firehose", files.any { it.readText() == payload })
        assertFalse(File(rotations, "app_log_rotated_old_0.log").exists())
        assertFalse(File(rotations, "app_log_rotated_old_1.log").exists())
        assertTrue(firehose().readText().contains("after rotation"))
        assertTrue(logDir().listFiles().orEmpty().none { it.name.startsWith("app_log_rotated_") })
    }

    @Test
    fun `lines land in exact submission order`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = LogRepository(RuntimeEnvironment.getApplication(), dispatcher, realScrubber)

        val n = 200
        repeat(n) { i -> repo.appendLog("line-$i\n") }
        advanceUntilIdle()

        assertEquals((0 until n).map { "line-$it" }, firehose().readLines())
    }

    @Test
    fun `DEBUG line goes to firehose only, not the shareable sink`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = LogRepository(RuntimeEnvironment.getApplication(), dispatcher, realScrubber)

        repo.appendLog("debug-only\n", Log.DEBUG)
        advanceUntilIdle()

        assertTrue(firehose().readText().contains("debug-only"))
        // Shareable sink saw nothing (below INFO) — file never created, contents empty.
        assertEquals("", repo.shareableLogContents())
    }

    /** #1448: no shareable file is an empty log; a file that cannot be read is a failure the export reports. */
    @Test
    fun `an unreadable shareable log throws instead of reading as empty`() = runTest {
        val repo = LogRepository(RuntimeEnvironment.getApplication(), StandardTestDispatcher(testScheduler), realScrubber)
        shareable().deleteRecursively()
        assertEquals("", repo.shareableLogContents())

        assertTrue(shareable().mkdirs())
        try {
            assertThrows(IOException::class.java) { repo.shareableLogContents() }
        } finally {
            shareable().deleteRecursively()
        }
    }

    @Test
    fun `INFO line goes to BOTH sinks when clean`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = LogRepository(RuntimeEnvironment.getApplication(), dispatcher, realScrubber)

        repo.appendLog("2026-01-01 00:00:00.000 [Idle] INFO/Milestone: offer received\n", Log.INFO)
        advanceUntilIdle()

        assertTrue(firehose().readText().contains("offer received"))
        assertTrue(repo.shareableLogContents().contains("offer received"))
        assertEquals(0, repo.autoScrubbedLineCount)
    }

    @Test
    fun `INFO line containing a marker is scrubbed at the sink, verbatim in firehose`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = LogRepository(RuntimeEnvironment.getApplication(), dispatcher, realScrubber)

        // Distinctive non-marker token = the "leaked" text; "Bank Account" is a real sensitive marker.
        val leaked = "2026-01-01 00:00:00.000 [Idle] INFO/Chat: SECRETSTORE Bank Account\n"
        repo.appendLog(leaked, Log.INFO)
        advanceUntilIdle()

        // Firehose keeps the DEBUG-product line verbatim.
        assertTrue(firehose().readText().contains("SECRETSTORE"))

        // Shareable sink: ONLY the redacted placeholder; the leaked token is absent from its bytes.
        val share = repo.shareableLogContents()
        assertFalse("raw leaked token must not reach the shareable file", share.contains("SECRETSTORE"))
        assertTrue(share.contains("[scrubbed:Bank Account]"))
        // Timestamp prefix survives for ordering context.
        assertTrue(share.contains("2026-01-01 00:00:00.000"))
        assertEquals(1, repo.autoScrubbedLineCount)
    }

    /** #1730: the Instacart checkout and receipt keywords scrub an INFO line; ordinary Instacart lines pass. */
    @Test
    fun `the Instacart checkout and receipt keywords scrub an INFO line, and ordinary lines pass`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = LogRepository(RuntimeEnvironment.getApplication(), dispatcher, realScrubber)
        val keywords = listOf("1. Select payment", "Confirm payment details by taking up to", "Right receipt edge", "Left receipt edge")
        keywords.forEachIndexed { i, keyword ->
            repo.appendLog("2026-12-01 00:00:0$i.000 [Idle] INFO/Pipeline: LEAKTOTAL$i $keyword\n", Log.INFO)
        }
        val ordinary = listOf(
            "2026-12-01 00:01:00.000 [Idle] INFO/Milestone: offer received platform=instacart pay=22.37 miles=13.7",
            "2026-12-01 00:01:01.000 [Idle] INFO/PipelineStats: app=0.233.1 screens=12 receipt=0 payment=0 select=0",
            "2026-12-01 00:01:02.000 [Idle] INFO/Milestone: delivery completed, receipt recorded, right edge",
        )
        ordinary.forEach { repo.appendLog("$it\n", Log.INFO) }
        advanceUntilIdle()

        val share = repo.shareableLogContents()
        keywords.indices.forEach { i -> assertFalse("line $i leaked", share.contains("LEAKTOTAL$i")) }
        keywords.forEach { assertTrue(it, share.contains("[scrubbed:$it]")) }
        ordinary.forEach { assertTrue("an ordinary line was scrubbed: $it", share.contains(it)) }
        assertEquals(keywords.size, repo.autoScrubbedLineCount)
    }

    @Test
    fun `evasion form (NBSP inside the marker) is still scrubbed`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = LogRepository(RuntimeEnvironment.getApplication(), dispatcher, realScrubber)

        // NBSP (U+00A0) between the two words — a plain `contains` would miss it; normalize folds it.
        val evasion = "2026-01-01 00:00:00.000 [Idle] INFO/Chat: LEAKSTORE Bank Account\n"
        repo.appendLog(evasion, Log.INFO)
        advanceUntilIdle()

        val share = repo.shareableLogContents()
        assertFalse(share.contains("LEAKSTORE"))
        assertTrue(share.contains("[scrubbed:"))
        assertEquals(1, repo.autoScrubbedLineCount)
    }

    @Test
    fun `a throwing scrubber is treated as a hit, never verbatim`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val throwing = LogScrubber { error("boom") }
        val repo = LogRepository(RuntimeEnvironment.getApplication(), dispatcher, throwing)

        repo.appendLog("2026-01-01 00:00:00.000 [Idle] INFO/X: LEAKY payload\n", Log.INFO)
        advanceUntilIdle()

        val share = repo.shareableLogContents()
        assertFalse("throwing scrubber must not fall through to verbatim", share.contains("LEAKY"))
        assertTrue(share.contains("[scrubbed:scrubber-error]"))
        assertEquals(1, repo.autoScrubbedLineCount)
    }

    @Test
    fun `an unbound (null) scrubber writes NOTHING to the shareable sink`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        // Default ctor arg is null — unbound.
        val repo = LogRepository(RuntimeEnvironment.getApplication(), dispatcher)

        repo.appendLog("2026-01-01 00:00:00.000 [Idle] INFO/X: milestone\n", Log.INFO)
        advanceUntilIdle()

        // Firehose still receives it (firehose never depends on the scrubber).
        assertTrue(firehose().readText().contains("milestone"))
        // Fail closed: no shareable output at all.
        assertEquals("", repo.shareableLogContents())
        assertFalse(shareable().exists())
    }

    /** #170 — text appended to the bug report after the sink passes the same scrubber, or is dropped. */
    @Test
    fun `export lines pass the sink's scrubber, and a missing or failing scrubber returns nothing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val app = RuntimeEnvironment.getApplication()
        val lines = listOf("Screen events: Allowed, 10/6/26, app 0.230.1, privacy notice 16", "LEAKSTORE Bank Account")

        val scrubbed = LogRepository(app, dispatcher, realScrubber).scrubForExport(lines)
        assertEquals(listOf(lines[0], "[scrubbed:Bank Account]"), scrubbed)

        assertEquals(null, LogRepository(app, dispatcher, LogScrubber { error("boom") }).scrubForExport(lines))
        assertEquals(null, LogRepository(app, dispatcher).scrubForExport(lines))
    }
}

