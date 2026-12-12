package cloud.trotter.log.gig.feature.settings

import android.content.Context
import android.content.ContentResolver
import android.database.Cursor
import android.os.Bundle
import android.net.Uri
import android.provider.DocumentsContract
import cloud.trotter.log.gig.core.data.analytics.CsvExporter
import cloud.trotter.log.gig.core.data.analytics.LedgerRepository
import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.analytics.ExpenseRecord
import cloud.trotter.log.gig.domain.analytics.FuelRecord
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.log.LogRepository
import cloud.trotter.log.gig.core.data.vehicle.DashVehicleRepository
import cloud.trotter.log.gig.core.data.vehicle.Garage
import cloud.trotter.log.gig.core.data.vehicle.GarageRepository
import cloud.trotter.log.gig.domain.model.vehicle.DashVehicle
import cloud.trotter.log.gig.domain.model.vehicle.DashVehicleKind
import cloud.trotter.log.gig.domain.model.vehicle.DashVehicleStamp
import cloud.trotter.log.gig.domain.model.vehicle.Vehicle
import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.capability.ConsentReceipt
import cloud.trotter.log.gig.domain.capability.ConsentReceiptReader
import cloud.trotter.log.gig.domain.capability.RuleCapability
import cloud.trotter.log.gig.domain.capability.RuleCapabilityGrants
import cloud.trotter.log.gig.domain.capability.StoredConsentReceipts
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.Mockito.mockStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import java.io.ByteArrayOutputStream
import timber.log.Timber
import java.time.ZoneId
import java.util.Locale

/**
 * #551 — the bug-report (shareable log) export assembles a header stating the auto-scrub count over
 * the shareable-sink body, and writes a header-only file when the log is empty (CSV empty-parity).
 * The CSV test mocks the SAF platform edge and exercises export through all five writes, including
 * the distinct expense and fuel arguments forwarded to the analytics repository.
 */
class DataExportViewModelTest {

    private fun viewModel() = DataExportViewModel(
        analyticsRepository = mock<AnalyticsRepository>(),
        ledgerRepository = mock(),
        logRepository = mock<LogRepository>(),
        dashVehicleRepository = mock(),
        garageRepository = mock(),
        capabilityGrants = mock(),
        receiptReader = mock(),
        context = mock(),
        ioDispatcher = Dispatchers.Unconfined,
    )

    @Test
    fun `export forwards ledger lists folded stamps and all garage vehicles and writes five files`() = assertCsvExport(readable = true)

    @Test
    fun `export uses an empty vehicle list when the garage is unreadable`() = assertCsvExport(readable = false)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun assertCsvExport(readable: Boolean) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val analytics: AnalyticsRepository = mock()
            val ledger: LedgerRepository = mock()
            val dashVehicles: DashVehicleRepository = mock()
            val garage: GarageRepository = mock()
            val context: Context = mock()
            val resolver: ContentResolver = mock()
            val tree: Uri = mock()
            val directory: Uri = mock()
            val listing: Uri = mock()
            val expenses = listOf(ExpenseRecord(11, "expense-dash", 100, ExpenseCategory.PARKING, 4.5, "meter", null))
            val fuel = listOf(FuelRecord(22, null, 200, 30.0, 10.0, 1000.0, 300))
            val stamps = listOf(
                DashVehicleStamp("dash", "retired", 120.0, 200, 2, DashVehicleKind.SWAP),
                DashVehicleStamp("dash", "active", 100.0, 100, 1, DashVehicleKind.START),
                DashVehicleStamp("unknown", null, null, 300, 3, DashVehicleKind.START),
            )
            val folded = listOf(DashVehicle("dash", "retired", 100, 100.0), DashVehicle("unknown", null, 300, null))
            val vehicles = listOf(Vehicle("active", "Current car", 0), Vehicle("retired", "Old car", 0, retiredAt = 1))
            val exportedVehicles = if (readable) vehicles else emptyList()
            val bundle = CsvExporter.Bundle("deliveries", "sessions", "summary", "expenses", "fuel")
            whenever(ledger.allExpenses()).thenReturn(expenses)
            whenever(ledger.allFuel()).thenReturn(fuel)
            whenever(dashVehicles.stamps).thenReturn(flowOf(stamps))
            whenever(garage.garage).thenReturn(flowOf(Garage(vehicles, "active", readable)))
            whenever(analytics.buildCsvExport(any(), any(), any(), any(), eq(expenses), eq(fuel), eq(folded), eq(exportedVehicles)))
                .thenReturn(bundle)
            whenever(context.contentResolver).thenReturn(resolver)
            resolver.listsEmpty()
            val outputs = linkedMapOf<String, ByteArrayOutputStream>()
            val streams = mutableMapOf<Uri, ByteArrayOutputStream>()
            whenever(resolver.openOutputStream(any<Uri>())).thenAnswer { streams[it.getArgument<Uri>(0)] }
            mockStatic(DocumentsContract::class.java).use { documents ->
                documents.`when`<String> { DocumentsContract.getTreeDocumentId(tree) }.thenReturn("root")
                documents.`when`<Uri> { DocumentsContract.buildDocumentUriUsingTree(tree, "root") }.thenReturn(directory)
                documents.`when`<Uri> { DocumentsContract.buildChildDocumentsUriUsingTree(tree, "root") }.thenReturn(listing)
                documents.`when`<Uri> {
                    DocumentsContract.createDocument(eq(resolver), eq(directory), eq("text/csv"), any())
                }.thenAnswer { call ->
                    val name = call.getArgument<String>(3)
                    val uri: Uri = mock()
                    val output = ByteArrayOutputStream()
                    outputs[name] = output
                    streams[uri] = output
                    uri
                }
                val vm = DataExportViewModel(analytics, ledger, mock(), dashVehicles, garage, mock(), mock(), context, dispatcher)
                vm.export(tree)
                runCurrent()
                verify(ledger).allExpenses()
                verify(ledger).allFuel()
                verify(analytics).buildCsvExport(
                    eq(ZoneId.systemDefault()), any(), eq(Long.MIN_VALUE), eq(Long.MAX_VALUE), eq(expenses), eq(fuel),
                    eq(folded), eq(exportedVehicles),
                )
                assertEquals(DataExportViewModel.ExportState.Success(5), vm.state.value)
                assertEquals(
                    mapOf(
                        "deliveries.csv" to "deliveries", "sessions.csv" to "sessions",
                        "summary.csv" to "summary", "expenses.csv" to "expenses", "fuel.csv" to "fuel",
                    ),
                    outputs.mapValues { it.value.toString(Charsets.UTF_8.name()) },
                )
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `buildLogFile states the scrub count and appends the body`() {
        val out = viewModel().buildLogFile(
            body = "2026-01-01 00:00:00.000 [Idle] INFO/Milestone: offer received\n",
            scrubbedLines = 3,
            receipts = "# Consent receipts: each choice, its date, the app version and the privacy notice version.\n",
        )
        assertTrue(out.contains("the app's main events, with known private details removed"))
        assertTrue("header must state the scrub count", out.contains("Private details were removed from 3 line(s)."))
        assertTrue(out.contains("offer received"))
        assertTrue("the receipts follow the log body", out.indexOf("# Consent receipts") > out.indexOf("offer received"))
    }

    @Test
    fun `buildLogFile emits a header-only file when the log is empty`() {
        val out = viewModel().buildLogFile(body = "", scrubbedLines = 0, receipts = consentReceiptsSection(emptyList()) { it })
        assertTrue(out.contains("the app's main events, with known private details removed"))
        assertTrue(out.contains("Private details were removed from 0 line(s)."))
        // No log body — header lines only, all commented.
        val nonCommentLines = out.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(emptyList<String>(), nonCommentLines)
    }

    private val labels = ReceiptLabels(
        allowed = "Allowed", denied = "Not allowed", format = "%1${'$'}s, %2${'$'}s, app %3${'$'}s, privacy notice %4${'$'}d",
        screenEvents = "Screen events", census = "Census", reviews = "Screen reviews",
    )
    private val zone = ZoneId.of("UTC")

    /** #170 — every stored receipt is listed: Screen events first, then the census (#1621), then capabilities by key, named where enumerated. */
    @Test
    fun `receipt lines list the Screen events, census and each capability receipt`() {
        val day = 1_791_244_800_000L // 2026-10-06 UTC
        val capability = RuleCapability(
            ruleId = "doordash.screen.offer", action = RuleAction.CONFIRM_DECLINE, targetBindName = "declineButton",
            key = "b-key", source = "asset:rules/doordash.json",
        )
        val lines = consentReceiptLines(
            eventReceipt = ConsentReceipt(day, "0.230.1+abc", 16, true),
            censusReceipt = ConsentReceipt(day, "0.233.1+abc", 20, false),
            reviewsReceipt = ConsentReceipt(day, "0.234.0+abc", 23, true),
            receipts = mapOf(
                "b-key" to ConsentReceipt(day, "0.230.1+abc", 16, false),
                "a-retired" to ConsentReceipt(day, "0.229.0+def", 15, true),
            ),
            capabilities = listOf(capability),
            labels = labels,
            zone = zone,
            locale = Locale.US,
        )
        assertEquals(5, lines.size)
        assertTrue(lines[0], lines[0].startsWith("Screen events: Allowed, "))
        assertTrue(lines[0], lines[0].endsWith(", app 0.230.1+abc, privacy notice 16"))
        assertTrue(lines[1], lines[1].startsWith("Census: Not allowed, "))
        assertTrue(lines[1], lines[1].endsWith("privacy notice 20"))
        assertTrue(lines[2], lines[2].startsWith("Screen reviews: Allowed, "))
        assertTrue(lines[2], lines[2].endsWith("privacy notice 23"))
        assertTrue(lines[3], lines[3].startsWith("Capability a-retired: Allowed, "))
        assertTrue(lines[3], lines[3].endsWith("privacy notice 15"))
        assertTrue(lines[4], lines[4].startsWith("confirm_decline on doordash.screen.offer (b-key): Not allowed, "))
    }

    /** #170 — the appended lines pass the sink's scrubber; a failed scrubber drops the section, never writes it raw. */
    @Test
    fun `the receipts section is scrubbed and dropped when the scrubber fails`() {
        val lines = listOf("Screen events: Allowed, x", "Capability k: Allowed, y")

        val scrubbed = consentReceiptsSection(lines) { input -> input.map { if ("k:" in it) "[scrubbed:marker]" else it } }
        assertTrue(scrubbed.contains("Screen events: Allowed, x\n"))
        assertTrue(scrubbed.contains("[scrubbed:marker]\n"))
        assertFalse(scrubbed.contains("Capability k"))

        val failed = consentReceiptsSection(lines) { null }
        assertTrue(failed.contains("# Left out: the privacy filter failed."))
        lines.forEach { assertFalse("never raw: $it", failed.contains(it)) }

        assertTrue(consentReceiptsSection(emptyList()) { error("not called") }.contains("# No choices recorded."))
    }

    /**
     * #170 (Sol F1) — the export reads the stored receipts through [ConsentReceiptReader], not the caches: a read
     * that answers late still exports what is stored, and a read that fails says the records are unavailable,
     * never "no choices".
     */
    @Test
    fun `exportLog waits for a slow receipt read and exports the stored receipts`() {
        val stored = StoredConsentReceipts(
            screenEvents = ConsentReceipt(1_791_244_800_000L, "0.230.1+abc", 16, true),
            capabilities = mapOf("k" to ConsentReceipt(1_791_244_800_000L, "0.230.1+abc", 16, false)),
            census = ConsentReceipt(1_791_244_800_000L, "0.233.1+abc", 20, true),
            reviews = ConsentReceipt(1_791_244_800_000L, "0.234.0+abc", 23, false),
        )
        val out = exportLogWith(object : ConsentReceiptReader {
            override suspend fun read(): StoredConsentReceipts {
                delay(5_000)
                return stored
            }
        })
        assertTrue(out, out.contains("Screen events: Allowed, "))
        assertTrue(out, out.contains("Capability k: Not allowed, "))
        assertTrue(out, out.contains("Census: Allowed, "))
        assertTrue(out, out.contains("Screen reviews: Not allowed, "))
        assertFalse(out, out.contains("No choices recorded"))
    }

    @Test
    fun `exportLog says the records are unavailable when the read fails`() {
        val out = exportLogWith(object : ConsentReceiptReader {
            override suspend fun read(): StoredConsentReceipts = throw java.io.IOException("store unreadable")
        })
        assertTrue(out, out.contains("# Consent records unavailable: they could not be read."))
        assertFalse(out, out.contains("No choices recorded"))
    }

    /** Runs [DataExportViewModel.exportLog] over a mocked SAF folder and returns the file it wrote. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun exportLogWith(reader: ConsentReceiptReader): String {
        var written = ""
        runTest { exportLogInto(reader) { written = it } }
        return written
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun kotlinx.coroutines.test.TestScope.exportLogInto(reader: ConsentReceiptReader, onWritten: (String) -> Unit) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val log: LogRepository = mock()
            whenever(log.shareableLogContents()).thenReturn("")
            whenever(log.autoScrubbedLineCount).thenReturn(0)
            whenever(log.scrubForExport(any())).thenAnswer { it.getArgument<List<String>>(0) }
            val grants: RuleCapabilityGrants = mock()
            whenever(grants.capabilities).thenReturn(MutableStateFlow(emptyList<RuleCapability>()))
            val context: Context = mock()
            val labels = mapOf(
                R.string.consent_receipt_allowed to "Allowed",
                R.string.consent_receipt_denied to "Not allowed",
                R.string.consent_receipt_format to "%1${'$'}s, %2${'$'}s, app %3${'$'}s, privacy notice %4${'$'}d",
                R.string.event_receipt_title to "Screen events",
                R.string.census_title to "Census",
                R.string.census_review_title to "Screen reviews",
            )
            whenever(context.getString(any())).thenAnswer { labels.getValue(it.getArgument<Int>(0)) }
            val resolver: ContentResolver = mock()
            whenever(context.contentResolver).thenReturn(resolver)
            resolver.listsEmpty()
            val tree: Uri = mock()
            val directory: Uri = mock()
            val listing: Uri = mock()
            val file: Uri = mock()
            val output = ByteArrayOutputStream()
            whenever(resolver.openOutputStream(file)).thenReturn(output)
            mockStatic(DocumentsContract::class.java).use { documents ->
                documents.`when`<String> { DocumentsContract.getTreeDocumentId(tree) }.thenReturn("root")
                documents.`when`<Uri> { DocumentsContract.buildDocumentUriUsingTree(tree, "root") }.thenReturn(directory)
                documents.`when`<Uri> { DocumentsContract.buildChildDocumentsUriUsingTree(tree, "root") }.thenReturn(listing)
                documents.`when`<Uri> {
                    DocumentsContract.createDocument(eq(resolver), eq(directory), eq("text/plain"), any())
                }.thenReturn(file)
                val vm = DataExportViewModel(mock(), mock(), log, mock(), mock(), grants, reader, context, dispatcher)
                vm.exportLog(tree)
                advanceUntilIdle()
                assertEquals(DataExportViewModel.LogExportState.Success(0), vm.logState.value)
            }
            onWritten(output.toString(Charsets.UTF_8.name()))
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Every INFO+ line logged while [block] runs. */
    private fun loggedDuring(block: () -> Unit): List<String> {
        val lines = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (priority >= android.util.Log.INFO) lines += message + (t?.let { " $it" } ?: "")
            }
        }
        Timber.plant(tree)
        try {
            block()
        } finally {
            Timber.uproot(tree)
        }
        return lines
    }

    /** A SAF folder holding [children] as (document id, display name); records what an export deletes and creates. */
    private class Folder(val root: String, vararg val children: Pair<String, String>) {
        val tree: Uri = mock()
        val directory: Uri = mock()
        val listing: Uri = mock()
        val childUris: Map<String, Uri> = children.associate { (id, _) -> id to mock<Uri>() }
        val deleted = mutableListOf<String>()
        val created = mutableListOf<String>()

        fun cursor(): Cursor = cursorOf(children.toList())
    }

    /** Every folder listing [this] resolver serves is complete and empty. */
    private fun ContentResolver.listsEmpty() {
        whenever(query(any<Uri>(), anyOrNull<Array<String>>(), anyOrNull<String>(), anyOrNull<Array<String>>(), anyOrNull<String>()))
            .thenAnswer { cursorOf(emptyList()) }
    }

    /**
     * #1449: a folder listing the provider did not give in full (none, an error, still loading) stops both exports as a
     * write failure before the folder changes: no question, no delete, no file created.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an incomplete folder listing fails before anything in the folder changes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val analytics: AnalyticsRepository = mock()
            val ledger: LedgerRepository = mock()
            val dashVehicles: DashVehicleRepository = mock()
            val garage: GarageRepository = mock()
            whenever(ledger.allExpenses()).thenReturn(emptyList())
            whenever(ledger.allFuel()).thenReturn(emptyList())
            whenever(dashVehicles.stamps).thenReturn(flowOf(emptyList()))
            whenever(garage.garage).thenReturn(flowOf(Garage(emptyList(), null, true)))
            whenever(analytics.buildCsvExport(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(CsvExporter.Bundle("deliveries", "sessions", "summary", "expenses", "fuel"))
            val log: LogRepository = mock()
            whenever(log.shareableLogContents()).thenReturn("")
            whenever(log.autoScrubbedLineCount).thenReturn(0)
            val reader = object : ConsentReceiptReader {
                override suspend fun read(): StoredConsentReceipts = throw java.io.IOException("store unreadable")
            }
            val rows = listOf("d1" to "deliveries.csv", "b1" to "giglog-bug-report.txt")
            val failed: Bundle = mock { on { getString(DocumentsContract.EXTRA_ERROR) } doReturn "provider error" }
            val loading: Bundle = mock { on { getBoolean(DocumentsContract.EXTRA_LOADING) } doReturn true }
            val listings = mapOf<String, () -> Cursor?>(
                "none" to { null },
                "error" to { cursorOf(rows, failed) },
                "loading" to { cursorOf(rows, loading) },
            )
            listings.forEach { (name, listing) ->
                val context: Context = mock()
                val resolver: ContentResolver = mock()
                whenever(context.contentResolver).thenReturn(resolver)
                whenever(resolver.query(any<Uri>(), anyOrNull<Array<String>>(), anyOrNull<String>(), anyOrNull<Array<String>>(), anyOrNull<String>()))
                    .thenAnswer { listing() }
                val tree: Uri = mock()
                val children: Uri = mock()
                val directory: Uri = mock()
                var changes = 0
                mockStatic(DocumentsContract::class.java).use { documents ->
                    documents.`when`<String> { DocumentsContract.getTreeDocumentId(tree) }.thenReturn("root")
                    documents.`when`<Uri> { DocumentsContract.buildDocumentUriUsingTree(tree, "root") }.thenReturn(directory)
                    documents.`when`<Uri> { DocumentsContract.buildChildDocumentsUriUsingTree(tree, "root") }.thenReturn(children)
                    documents.`when`<Boolean> { DocumentsContract.deleteDocument(anyOrNull(), anyOrNull()) }.thenAnswer { changes++; true }
                    documents.`when`<Uri> { DocumentsContract.createDocument(anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()) }.thenAnswer { changes++; null }
                    val vm = DataExportViewModel(analytics, ledger, log, dashVehicles, garage, mock(), reader, context, dispatcher)
                    vm.export(tree)
                    runCurrent()
                    vm.exportLog(tree)
                    runCurrent()
                    assertEquals(name, DataExportViewModel.ExportState.Error(ExportFailure.WRITE), vm.state.value)
                    assertEquals(name, DataExportViewModel.LogExportState.Error(ExportFailure.WRITE), vm.logState.value)
                    assertEquals(name, 0, changes)
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * #1449: a folder that already holds an export's files is only listed until the dasher answers. Cancel leaves
     * every file; Replace deletes only the export's own names and writes them; a fresh folder writes with no question.
     * CSV and bug report alike.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `replacement waits for confirmation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val analytics: AnalyticsRepository = mock()
            val ledger: LedgerRepository = mock()
            val dashVehicles: DashVehicleRepository = mock()
            val garage: GarageRepository = mock()
            whenever(ledger.allExpenses()).thenReturn(emptyList())
            whenever(ledger.allFuel()).thenReturn(emptyList())
            whenever(dashVehicles.stamps).thenReturn(flowOf(emptyList()))
            whenever(garage.garage).thenReturn(flowOf(Garage(emptyList(), null, true)))
            whenever(analytics.buildCsvExport(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(CsvExporter.Bundle("deliveries", "sessions", "summary", "expenses", "fuel"))
            val log: LogRepository = mock()
            whenever(log.shareableLogContents()).thenReturn("")
            whenever(log.autoScrubbedLineCount).thenReturn(0)
            val reader = object : ConsentReceiptReader {
                override suspend fun read(): StoredConsentReceipts = throw java.io.IOException("store unreadable")
            }
            val context: Context = mock()
            val resolver: ContentResolver = mock()
            whenever(context.contentResolver).thenReturn(resolver)
            whenever(resolver.openOutputStream(any<Uri>())).thenAnswer { ByteArrayOutputStream() }

            val used = Folder(
                "used", "d1" to "deliveries.csv", "n1" to "notes.txt", "s1" to "summary.csv", "b1" to "giglog-bug-report.txt",
            )
            val fresh = Folder("fresh")
            val folders = listOf(used, fresh)
            whenever(resolver.query(any<Uri>(), anyOrNull<Array<String>>(), anyOrNull<String>(), anyOrNull<Array<String>>(), anyOrNull<String>()))
                .thenAnswer { call -> folders.single { it.listing == call.getArgument<Uri>(0) }.cursor() }
            val csvNames = listOf("deliveries.csv", "sessions.csv", "summary.csv", "expenses.csv", "fuel.csv")

            mockStatic(DocumentsContract::class.java).use { documents ->
                folders.forEach { folder ->
                    documents.`when`<String> { DocumentsContract.getTreeDocumentId(folder.tree) }.thenReturn(folder.root)
                    documents.`when`<Uri> { DocumentsContract.buildDocumentUriUsingTree(folder.tree, folder.root) }
                        .thenReturn(folder.directory)
                    documents.`when`<Uri> { DocumentsContract.buildChildDocumentsUriUsingTree(folder.tree, folder.root) }
                        .thenReturn(folder.listing)
                    folder.childUris.forEach { (id, uri) ->
                        documents.`when`<Uri> { DocumentsContract.buildDocumentUriUsingTree(folder.tree, id) }.thenReturn(uri)
                    }
                }
                documents.`when`<Boolean> { DocumentsContract.deleteDocument(eq(resolver), any()) }.thenAnswer { call ->
                    val uri = call.getArgument<Uri>(1)
                    folders.forEach { folder ->
                        folder.childUris.entries.firstOrNull { it.value == uri }?.let { (id, _) ->
                            folder.deleted += folder.children.single { it.first == id }.second
                        }
                    }
                    true
                }
                documents.`when`<Uri> { DocumentsContract.createDocument(eq(resolver), any(), any(), any()) }.thenAnswer { call ->
                    folders.single { it.directory == call.getArgument<Uri>(1) }.created += call.getArgument<String>(3)
                    mock<Uri>()
                }
                val vm = DataExportViewModel(analytics, ledger, log, dashVehicles, garage, mock(), reader, context, dispatcher)

                vm.export(used.tree)
                runCurrent()
                assertEquals(DataExportViewModel.ExportState.ConfirmReplace(listOf("deliveries.csv", "summary.csv")), vm.state.value)
                vm.cancelReplace()
                runCurrent()
                assertEquals(DataExportViewModel.ExportState.Idle, vm.state.value)
                assertEquals(emptyList<String>(), used.deleted)
                assertEquals(emptyList<String>(), used.created)

                vm.export(used.tree)
                runCurrent()
                vm.confirmReplace()
                runCurrent()
                assertEquals(DataExportViewModel.ExportState.Success(5), vm.state.value)
                assertEquals(listOf("deliveries.csv", "summary.csv"), used.deleted)
                assertEquals(csvNames, used.created)

                vm.exportLog(used.tree)
                runCurrent()
                assertEquals(DataExportViewModel.LogExportState.ConfirmReplace(listOf("giglog-bug-report.txt")), vm.logState.value)
                vm.cancelLogReplace()
                runCurrent()
                assertEquals(DataExportViewModel.LogExportState.Idle, vm.logState.value)
                assertEquals(listOf("deliveries.csv", "summary.csv"), used.deleted)

                vm.exportLog(used.tree)
                runCurrent()
                vm.confirmLogReplace()
                runCurrent()
                assertEquals(DataExportViewModel.LogExportState.Success(0), vm.logState.value)
                assertEquals(listOf("deliveries.csv", "summary.csv", "giglog-bug-report.txt"), used.deleted)
                assertEquals(csvNames + "giglog-bug-report.txt", used.created)

                vm.export(fresh.tree)
                runCurrent()
                vm.exportLog(fresh.tree)
                runCurrent()
                assertEquals(DataExportViewModel.ExportState.Success(5), vm.state.value)
                assertEquals(DataExportViewModel.LogExportState.Success(0), vm.logState.value)
                assertEquals(csvNames + "giglog-bug-report.txt", fresh.created)
                assertEquals(emptyList<String>(), fresh.deleted)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * #1448: a failed export names its step on screen and never the exception; the log gets the class and the step,
     * never the message (which can carry the chosen folder's path).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `failed exports name the step and keep exception text out of the UI and the log`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val ledger: LedgerRepository = mock()
            whenever(ledger.allExpenses()).thenThrow(IllegalStateException(FOLDER_PATH))
            val readVm = DataExportViewModel(mock(), ledger, mock(), mock(), mock(), mock(), mock(), mock(), dispatcher)
            val readLog = loggedDuring {
                readVm.export(mock())
                runCurrent()
            }
            assertEquals(DataExportViewModel.ExportState.Error(ExportFailure.READ), readVm.state.value)
            assertTrue(readLog.toString(), readLog.any { "READ" in it && "IllegalStateException" in it })

            val analytics: AnalyticsRepository = mock()
            val okLedger: LedgerRepository = mock()
            val dashVehicles: DashVehicleRepository = mock()
            val garage: GarageRepository = mock()
            whenever(okLedger.allExpenses()).thenReturn(emptyList())
            whenever(okLedger.allFuel()).thenReturn(emptyList())
            whenever(dashVehicles.stamps).thenReturn(flowOf(emptyList()))
            whenever(garage.garage).thenReturn(flowOf(Garage(emptyList(), null, true)))
            whenever(analytics.buildCsvExport(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(CsvExporter.Bundle("deliveries", "sessions", "summary", "expenses", "fuel"))
            val context: Context = mock()
            whenever(context.contentResolver).thenReturn(mock())
            val tree: Uri = mock()
            val writeVm = DataExportViewModel(analytics, okLedger, mock(), dashVehicles, garage, mock(), mock(), context, dispatcher)
            val writeLog = mockStatic(DocumentsContract::class.java).use { documents ->
                documents.`when`<String> { DocumentsContract.getTreeDocumentId(tree) }
                    .thenThrow(SecurityException(FOLDER_PATH))
                loggedDuring {
                    writeVm.export(tree)
                    runCurrent()
                }
            }
            assertEquals(DataExportViewModel.ExportState.Error(ExportFailure.WRITE), writeVm.state.value)
            assertTrue(writeLog.toString(), writeLog.any { "WRITE" in it && "SecurityException" in it })

            val log: LogRepository = mock()
            // The real reader throws for a shareable log that exists but cannot be read (LogRepositoryTest).
            whenever(log.shareableLogContents()).thenAnswer { throw java.io.IOException(FOLDER_PATH) }
            val logVm = DataExportViewModel(mock(), mock(), log, mock(), mock(), mock(), mock(), mock(), dispatcher)
            val logLog = loggedDuring {
                logVm.exportLog(mock())
                runCurrent()
            }
            assertEquals(DataExportViewModel.LogExportState.Error(ExportFailure.READ), logVm.logState.value)

            (readLog + writeLog + logLog).forEach { assertFalse(it, FOLDER_PATH in it) }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private companion object {
        const val FOLDER_PATH = "content://com.android.externalstorage.documents/tree/primary%3APrivate"
    }
}

/** A folder listing of (document id, display name) rows; [extras] are the provider's, such as an error. */
private fun cursorOf(rows: List<Pair<String, String>>, extras: Bundle? = null): Cursor {
    var at = -1
    return mock {
        on { moveToNext() } doAnswer { ++at < rows.size }
        on { getString(0) } doAnswer { rows[at].first }
        on { getString(1) } doAnswer { rows[at].second }
        on { getExtras() } doReturn extras
    }
}
