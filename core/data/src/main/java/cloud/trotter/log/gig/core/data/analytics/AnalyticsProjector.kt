package cloud.trotter.log.gig.core.data.analytics

import androidx.room.withTransaction
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.core.database.analytics.AnalyticsProjectionStateEntity
import cloud.trotter.log.gig.core.database.analytics.SessionRecordEntity
import cloud.trotter.log.gig.core.database.event.AppEventDao
import cloud.trotter.log.gig.domain.analytics.DeliveryAdjustmentFold
import cloud.trotter.log.gig.domain.analytics.ReceiptRepriceFold
import cloud.trotter.log.gig.domain.analytics.DeliveryFold
import cloud.trotter.log.gig.domain.analytics.ExpenseLoggedFold
import cloud.trotter.log.gig.domain.analytics.FuelFillupFold
import cloud.trotter.log.gig.domain.analytics.LegState
import cloud.trotter.log.gig.domain.analytics.LegStateCodec
import cloud.trotter.log.gig.domain.analytics.LedgerVoidFold
import cloud.trotter.log.gig.domain.analytics.ManualDeliveryRemoveFold
import cloud.trotter.log.gig.domain.analytics.ManualSourceLinkFold
import cloud.trotter.log.gig.domain.analytics.OfferUnassignFold
import cloud.trotter.log.gig.domain.analytics.OfferFold
import cloud.trotter.log.gig.domain.analytics.OfferOutcomeCorrectionFold
import cloud.trotter.log.gig.domain.analytics.OfferReconcileFold
import cloud.trotter.log.gig.domain.analytics.OfferTieAnswerFold
import cloud.trotter.log.gig.domain.analytics.OfferTieUndoFold
import cloud.trotter.log.gig.domain.analytics.PayAdjustmentFold
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.analytics.PickupFold
import cloud.trotter.log.gig.domain.analytics.ReceiptFold
import cloud.trotter.log.gig.domain.analytics.ReceiptMatchFold
import cloud.trotter.log.gig.domain.analytics.ReceiptMatchUndoFold
import cloud.trotter.log.gig.domain.analytics.JobOfferPayFold
import cloud.trotter.log.gig.domain.analytics.JobSettlementFold
import cloud.trotter.log.gig.domain.analytics.RecordFolds
import cloud.trotter.log.gig.domain.analytics.SessionAssignFold
import cloud.trotter.log.gig.domain.analytics.SessionFoldContext
import cloud.trotter.log.gig.domain.analytics.SessionMilesCorrectionFold
import cloud.trotter.log.gig.domain.analytics.SessionReportCorrectionFold
import cloud.trotter.log.gig.domain.analytics.StoreResolution
import cloud.trotter.log.gig.domain.evaluation.NetProfit
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The durable analytics read-model projector (#314) — the event-sourced CQRS fold of the
 * `app_events` log into the `delivery_records` / `session_records` / `offer_records` tables.
 *
 * **Trigger:** it observes the DB, not the engine — `AppEventDao.maxSequenceId()` (Room-invalidation
 * driven) wakes a catch-up drain whenever new events land. The one-time **backfill is just the first
 * drain from watermark 0** — there is no separate backfill path, so backfill ≡ incremental and every
 * test of the incremental loop tests the backfill. A `projectorVersion` bump wipes the records and
 * refolds the whole log (rebuild ≡ backfill).
 *
 * **Exactly-once:** each batch writes its records AND advances the watermark in ONE
 * `db.withTransaction`, so a crash rolls the whole batch back and it re-folds cleanly. That atomic
 * watermark is what makes it exactly-once: a committed batch is never re-folded. (The seq-PK
 * `REPLACE` on delivery/offer rows makes re-writing THOSE idempotent, but the session counters are
 * folded increments — re-folding a committed batch would double them, which the watermark prevents;
 * idempotency does not rest on the PKs alone.)
 *
 * **Purity boundary:** fold arithmetic lives in `:domain` [RecordFolds] (pure, `:domain:test`);
 * row-local delivery corrections live in [DeliveryCorrections] (pure, `:core:data:test`).
 * this orchestrator owns only the impure edges — paging, restart-correct context hydration from the
 * record tables, the inferred-close DB query, the live-economy read for the `CURRENT_FALLBACK`
 * frozen basis, and the transaction.
 *
 * **Privacy (Principle 6/7):** no new capture, no network, no new PII surface — it re-reads a log
 * that already passed the edge hash (`customerHash`/`addressHash` are sha256). The one INFO
 * milestone and the per-batch DEBUG line carry **counts only**, never store/customer text.
 */
@Singleton
class AnalyticsProjector @Inject constructor(
    private val db: GigLogDatabase,
    private val appEventRepo: AppEventRepo,
    private val appEventDao: AppEventDao,
    private val analyticsDao: AnalyticsDao,
    private val appPreferencesRepository: AppPreferencesRepository,
) {

    private val ledgerDao = db.ledgerDao()
    private val receiptDao = db.receiptDao()
    private val receiptMatchApply = ReceiptMatchApply(analyticsDao, receiptDao, db.receiptMatchDao()) // #1599
    private val jobSettlementApply = JobSettlementApply(analyticsDao, receiptDao, db.receiptMatchDao()) // #1601
    private val jobOfferPayApply = JobOfferPayApply(analyticsDao, db.receiptMatchDao()) // #1490

    /** #159 store-resolution runner (row adapter over the pure `StoreResolver` core), run inside the
     *  batch transaction against the job's committed rows. */
    private val storeResolutionRunner = StoreResolutionRunner(analyticsDao)
    private val deliveryCorrectionApply = DeliveryCorrectionApply(db, analyticsDao, storeResolutionRunner)
    private val sessionAssignApply = SessionAssignApply(analyticsDao)
    private val offerOutcomeApply = OfferOutcomeApply(analyticsDao)
    private val offerTieApply = OfferTieApply(analyticsDao, appEventDao, db.receiptMatchDao(), storeResolutionRunner) // #1606

    private val rebuildingFlag = MutableStateFlow(false)

    /**
     * True from a version rebuild's wipe until a drain after it completes. A refold that throws leaves
     * it set: the wipe is committed and the stored version is already current, so the supervised retry
     * would not set it again, and the partial records must stay held back until that retry's drain
     * finishes. Cancellation of the projector clears it. Only this class writes it. The stored
     * watermark cannot show a rebuild (the wipe writes the new version and watermark 0 in one
     * transaction), so this is the one source `RecordsStatusRepository` reads for REBUILDING.
     */
    val rebuilding: StateFlow<Boolean> = rebuildingFlag.asStateFlow()

    /** Started from `GigLogApplication.onCreate` (NOT debug-gated). */
    fun start(scope: CoroutineScope) {
        scope.launch {
            var backoffMs = INITIAL_BACKOFF_MS
            // Supervise the projection (#430 pattern): a transient failure (SQLite IO, disk pressure)
            // must not silence the projector for the rest of the process. The atomic watermark kept
            // the committed state intact through any rolled-back batch, so on a crash we log ERROR,
            // back off, and resubscribe — resuming from where the watermark left off.
            // The supervision loop leaves only through cancellation (a scope stop, also mid-backoff after
            // a failed refold), so that is where an unfinished rebuild's flag clears; a throw alone keeps
            // it (clearingRebuildFlag) for the retry's drain to clear.
            try {
                while (isActive) {
                    try {
                        // The first drain from watermark 0 is the backfill/rebuild; log ONE INFO milestone.
                        var backfillFrom = 0L
                        val backfill = clearingRebuildFlag {
                            rebuildIfVersionChanged()
                            backfillFrom = currentWatermark()
                            drain()
                        }
                        if (backfillFrom == 0L && backfill.events > 0) {
                            Timber.tag(TAG).i(
                                "Analytics backfill complete: %d events → %d deliveries, %d sessions, %d offers",
                                backfill.events, backfill.deliveries, backfill.sessions, backfill.offers,
                            )
                        }

                        backoffMs = INITIAL_BACKOFF_MS // healthy — reset the backoff before steady state
                        // Steady state: every new max wakes an incremental drain (per-batch DEBUG only).
                        // collect() only returns on cancellation, so control leaves this block only via a
                        // throw (caught below) or cancellation (rethrown).
                        appEventDao.maxSequenceId().conflate().collect { drain() }
                        return@launch
                    } catch (e: CancellationException) {
                        throw e // cooperative cancellation — never swallow it
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Analytics projector crashed; resubscribing in %d ms", backoffMs)
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                    }
                }
            } catch (e: CancellationException) {
                rebuildingFlag.value = false
                throw e
            }
            rebuildingFlag.value = false // the loop also ends when the scope is no longer active
        }
    }

    /** Aggregate counts for one drain (a run of catch-up batches). */
    data class DrainStats(
        val events: Int = 0,
        val deliveries: Int = 0,
        val sessions: Int = 0,
        val offers: Int = 0,
        val adjustmentSkips: Int = 0,
    )

    /**
     * Run the version-rebuild check then drain the log once — the whole projection, synchronously.
     * `start` uses this shape for the first (backfill) pass; tests drive it directly for a
     * deterministic fold with no live `maxSequenceId` collector.
     */
    suspend fun catchUp(): DrainStats = clearingRebuildFlag {
        rebuildIfVersionChanged()
        drain()
    }

    /**
     * Runs [block] (a version check and the drain after it) and clears [rebuilding] when it completes
     * or is cancelled. Any other failure leaves an unfinished rebuild flagged for the next attempt.
     */
    private suspend fun <T> clearingRebuildFlag(block: suspend () -> T): T {
        val result = try {
            block()
        } catch (e: CancellationException) {
            rebuildingFlag.value = false
            throw e
        }
        rebuildingFlag.value = false
        return result
    }

    /** Fold catch-up batches until the log is drained past the watermark. */
    private suspend fun drain(): DrainStats {
        // FIX 2 (drain-stable economy): read the live economy's cpm ONCE per drain/rebuild cycle and
        // thread it through every batch. A per-batch read let an economy edit mid-refold freeze
        // DIFFERENT `CURRENT_FALLBACK` cpm across batches of ONE rebuild — non-reproducible even by a
        // second refold. One read per drain makes a whole drain economy-consistent by construction.
        val currentCpm = currentCostPerMile()
        var acc = DrainStats()
        while (true) {
            val batch = foldBatch(BATCH_SIZE, currentCpm) ?: break
            acc = DrainStats(
                events = acc.events + batch.events,
                deliveries = acc.deliveries + batch.deliveries,
                sessions = acc.sessions + batch.sessions,
                offers = acc.offers + batch.offers,
                adjustmentSkips = acc.adjustmentSkips + batch.adjustmentSkips,
            )
        }
        return acc
    }

    /**
     * Fold ONE page of events after the watermark and commit records + the advanced watermark in one
     * transaction. Public test/direct-call entrypoint: reads a fresh economy cpm then delegates to
     * [foldBatch]. [limit] pages the fold (bounded memory over a long log); a test passes a small
     * limit to force multi-batch behaviour and simulate a restart between batches. The [drain] loop
     * uses [foldBatch] directly so a whole drain shares ONE cpm read (FIX 2).
     */
    suspend fun processBatch(limit: Int = BATCH_SIZE): DrainStats? = foldBatch(limit, currentCostPerMile())

    /**
     * Fold ONE page of events against a pre-read [currentCpm], committing records + the advanced
     * watermark in one transaction. Returns the batch's counts, or null when the log is already
     * drained.
     */
    private suspend fun foldBatch(limit: Int, currentCpm: Double?): DrainStats? {
        val watermark = currentWatermark()
        val events = appEventRepo.getEventsAfter(after = watermark, limit = limit)
        if (events.isEmpty()) return null

        val contexts = HashMap<String, SessionFoldContext>()
        val touched = LinkedHashSet<String>()
        val deliveries = ArrayList<DeliveryFold>()
        val offers = ArrayList<OfferFold>()
        val pickups = ArrayList<PickupFold>()          // #159 visits rows
        // #1598 receipt evidence rows, written in log order among the corrections (#1599: a match reads the receipt as
        // of its own log position in every batch shape).
        val receipts = ArrayList<Adjustment>()
        val resolutions = ArrayList<ResolutionTask>()  // #159 store-resolution triggers (seq-ordered)
        // FIX 1: one event-sequence-ordered stream of adjustment decisions (PAY_ADJUSTMENT +
        // DELIVERY_ADJUSTMENT interleaved), NOT two type-partitioned lists. Type-order apply mis-ordered
        // a PA sequenced after a DA on the same row when they shared a batch (incremental ≠ refold).
        val adjustments = ArrayList<Adjustment>()
        var skips = 0

        for (ev in events) {
            val sid = ev.event.sessionId
            val ctxIn = sid?.let { contexts[it] ?: hydrate(it) }
            val outcome = RecordFolds.foldEvent(ev, ctxIn, currentCpm)

            if (outcome.skip != null) skips++
            outcome.delivery?.let { deliveries += it }
            outcome.offer?.let { offers += it }
            outcome.pickup?.let { pickups += it }
            outcome.receipt?.let { receipts += Adjustment.Receipt(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.resolution?.let { resolutions += ResolutionTask(ev.sequenceId, it) }
            outcome.payAdjustment?.let { adjustments += Adjustment.Pay(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.expenseLogged?.let { adjustments += Adjustment.ExpenseLogged(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.fuelFillup?.let { adjustments += Adjustment.FuelFillup(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.ledgerVoid?.let { adjustments += Adjustment.LedgerVoid(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.deliveryAdjustment?.let { adjustments += Adjustment.Delivery(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.receiptReprice?.let { adjustments += Adjustment.ReceiptReprice(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.sessionReportCorrection?.let { adjustments += Adjustment.SessionReportCorrect(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.sessionMilesCorrection?.let { adjustments += Adjustment.SessionMilesCorrect(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.sessionAssign?.let { adjustments += Adjustment.SessionAssign(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.offerReconcile?.let { adjustments += Adjustment.OfferReconcile(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.offerOutcomeCorrection?.let { adjustments += Adjustment.OfferOutcomeCorrect(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.offerUnassign?.let { adjustments += Adjustment.OfferUnassign(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.manualSourceLink?.let { adjustments += Adjustment.ManualSourceLink(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.manualDeliveryRemove?.let { adjustments += Adjustment.ManualDeliveryRemove(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.receiptMatch?.let { adjustments += Adjustment.ReceiptMatch(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.receiptMatchUndo?.let { adjustments += Adjustment.ReceiptMatchUndo(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.jobSettlement?.let { adjustments += Adjustment.JobSettlement(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.jobOfferPay?.let { adjustments += Adjustment.JobOfferPay(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.offerTieAnswer?.let { adjustments += Adjustment.OfferTieAnswer(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.offerTieUndo?.let { adjustments += Adjustment.OfferTieUndo(ev.sequenceId, ev.event.occurredAt, it) }
            outcome.context?.let { ctx ->
                contexts[ctx.sessionId] = ctx
                touched += ctx.sessionId
            }
            // A fresh DASH_START infers the close of any still-open session on the same platform —
            // a crash-orphaned dash the next one ends. (freshSession is false for a RECOVERY
            // re-start of an already-started session, so that path does not re-close anything.)
            // #159 F3: each inferred-closed session is also a store-resolution trigger.
            if (outcome.freshSession) {
                outcome.context?.let { inferredCloseOpenSessions(it, contexts, touched, resolutions, ev.sequenceId) }
            }
        }

        val lastSeq = events.last().sequenceId
        var adjustmentSkips = 0
        db.withTransaction {
            // #159 transaction order (M1/M2): deliveries → offers → pickups → sessions → adjustments →
            // resolutions → watermark. Pickups + offers + adjustments are strictly BEFORE resolutions,
            // so a same-batch pickup is an available anchor, the same-batch offer is linkable, and a
            // same-batch store correction is already pinned when resolution runs.
            deliveries.forEach { analyticsDao.upsertDelivery(it.toEntity()) }
            offers.forEach { analyticsDao.upsertOffer(it.toEntity()) }
            pickups.forEach { analyticsDao.upsertPickup(it.toEntity()) }
            touched.forEach { sid -> contexts[sid]?.let { analyticsDao.upsertSession(it.toEntity()) } }
            // Apply the driver corrections AFTER the batch's own delivery upserts (so a same-batch
            // target is already written) and before the watermark, in ONE event-sequence order (FIX 1).
            // Each apply reads its target row fresh by-PK, so two edits of one row compose in log order.
            // Determinism: a correction always sequences after its target's completion, so a from-zero
            // refold replays this same ascending order and reproduces identical rows.
            // #1606: a tie answer or its undo changes which offers store resolution may link, so the resolutions
            // logged before it run first, as they would have in an earlier batch; every other correction keeps the
            // order below (all corrections, then all resolutions).
            val pendingResolutions = ArrayDeque(resolutions.sortedBy { it.sequenceId })
            suspend fun resolveBefore(sequenceId: Long) {
                while ((pendingResolutions.firstOrNull()?.sequenceId ?: Long.MAX_VALUE) < sequenceId) {
                    storeResolutionRunner.resolve(pendingResolutions.removeFirst().resolution)
                }
            }
            (adjustments + receipts).sortedBy { it.sequenceId }.forEach { adj ->
                val skipped = when (adj) {
                    is Adjustment.ExpenseLogged -> ledgerDao.applyExpenseLogged(adj.fold)
                    is Adjustment.FuelFillup -> ledgerDao.applyFuelFillup(adj.fold)
                    is Adjustment.LedgerVoid -> ledgerDao.applyLedgerVoid(adj.fold)
                    is Adjustment.Pay -> deliveryCorrectionApply.applyPayAdjustment(adj.fold, adj.occurredAt)
                    is Adjustment.Delivery -> deliveryCorrectionApply.applyDeliveryAdjustment(adj.fold, adj.occurredAt)
                    is Adjustment.ReceiptReprice -> deliveryCorrectionApply.applyReceiptReprice(adj.fold)
                    is Adjustment.SessionReportCorrect -> {
                        // #1134 (fable review F1/F3): by-PK write only; the written triple (never a re-read) is
                        // copied onto any in-memory context so a later same-batch upsert cannot wipe it.
                        val written = analyticsDao.applySessionReportCorrection(adj.fold, adj.occurredAt)
                        if (written != null) {
                            contexts[adj.fold.sessionId]?.let { ctx ->
                                contexts[adj.fold.sessionId] = ctx.copy(
                                    reportOverrideMode = written.mode,
                                    reportOverride = written.value,
                                    reportCorrectedAt = written.correctedAt,
                                )
                            }
                        }
                        written == null
                    }
                    is Adjustment.SessionMilesCorrect -> {
                        // #1535: the #1134 discipline: by-PK write, then the written override onto any in-memory context.
                        val written = analyticsDao.applySessionMilesCorrection(adj.fold)
                        if (written != null) {
                            contexts[adj.fold.sessionId]?.let { ctx ->
                                contexts[adj.fold.sessionId] = ctx.copy(milesOverride = written.miles)
                            }
                        }
                        written == null
                    }
                    is Adjustment.SessionAssign -> sessionAssignApply.applySessionAssign(adj.fold)
                    is Adjustment.OfferReconcile -> offerOutcomeApply.applyOfferReconcile(adj.fold, adj.sequenceId)
                    is Adjustment.OfferOutcomeCorrect -> offerOutcomeApply.applyOfferOutcomeCorrection(adj.fold)
                    is Adjustment.OfferUnassign -> analyticsDao.applyOfferUnassign(adj.fold) // #1517
                    is Adjustment.ManualSourceLink -> analyticsDao.applyManualSourceLink(adj.fold) // #1517
                    is Adjustment.ManualDeliveryRemove -> {
                        // #1517: the row goes; a store key only it held goes too (the #906 sweep).
                        val removed = analyticsDao.applyManualDeliveryRemove(adj.fold)
                        removed?.storeKey?.let { storeResolutionRunner.deleteStoreIfUnreferenced(it) }
                        removed == null
                    }
                    is Adjustment.Receipt -> receiptDao.upsert(adj.fold.toEntity()).let { false } // the latest revision wins
                    is Adjustment.ReceiptMatch -> receiptMatchApply.applyMatch(adj.fold) // #1599
                    is Adjustment.ReceiptMatchUndo -> receiptMatchApply.applyUndo(adj.fold)
                    is Adjustment.JobSettlement -> jobSettlementApply.apply(adj.fold) // #1601
                    is Adjustment.JobOfferPay -> jobOfferPayApply.apply(adj.fold) // #1490
                    is Adjustment.OfferTieAnswer -> {
                        resolveBefore(adj.sequenceId)
                        offerTieApply.applyAnswer(adj.fold) // #1606
                    }
                    is Adjustment.OfferTieUndo -> {
                        resolveBefore(adj.sequenceId)
                        offerTieApply.applyUndo(adj.fold)
                    }
                }
                if (skipped) adjustmentSkips++
            }
            // #159: store resolution reads the just-committed rows for each triggered job and stamps the
            // storeKey back onto them (resolve-from-rows, F1). sequenceId-ordered (M1) so incremental
            // fold ≡ from-zero refold.
            while (pendingResolutions.isNotEmpty()) storeResolutionRunner.resolve(pendingResolutions.removeFirst().resolution)
            analyticsDao.setWatermark(
                AnalyticsProjectionStateEntity(watermarkSequenceId = lastSeq, projectorVersion = PROJECTOR_VERSION),
            )
        }

        Timber.tag(TAG).d(
            "batch: %d events (→seq %d) → %d deliveries, %d offers, %d sessions, %d re-priced, %d skipped",
            events.size, lastSeq, deliveries.size, offers.size, touched.size,
            adjustments.size - adjustmentSkips, skips,
        )
        if (skips > 0) {
            Timber.tag(TAG).w("batch skipped %d event(s) with a missing/malformed payload", skips)
        }
        return DrainStats(events.size, deliveries.size, touched.size, offers.size, adjustmentSkips)
    }

    /**
     * A driver correction to apply by-PK inside the batch transaction, carrying the source event's
     * [sequenceId] so the two correction event types merge into ONE log-ordered stream (FIX 1).
     */
    private sealed interface Adjustment {
        val sequenceId: Long
        /** The source event's own `occurredAt` — the driver-edit stamp (#1033 round 6). */
        val occurredAt: Long
        data class ExpenseLogged(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: ExpenseLoggedFold,
        ) : Adjustment
        data class FuelFillup(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: FuelFillupFold,
        ) : Adjustment
        data class LedgerVoid(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: LedgerVoidFold,
        ) : Adjustment
        data class Pay(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: PayAdjustmentFold,
        ) : Adjustment
        data class Delivery(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: DeliveryAdjustmentFold,
        ) : Adjustment
        data class ReceiptReprice(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: ReceiptRepriceFold,
        ) : Adjustment
        data class SessionReportCorrect(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: SessionReportCorrectionFold,
        ) : Adjustment
        data class SessionMilesCorrect(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: SessionMilesCorrectionFold,
        ) : Adjustment
        data class SessionAssign(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: SessionAssignFold,
        ) : Adjustment
        data class OfferReconcile(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: OfferReconcileFold,
        ) : Adjustment
        data class OfferOutcomeCorrect(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: OfferOutcomeCorrectionFold,
        ) : Adjustment
        data class OfferUnassign(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: OfferUnassignFold,
        ) : Adjustment
        data class ManualSourceLink(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: ManualSourceLinkFold,
        ) : Adjustment
        data class ManualDeliveryRemove(
            override val sequenceId: Long,
            override val occurredAt: Long,
            val fold: ManualDeliveryRemoveFold,
        ) : Adjustment
        data class Receipt(override val sequenceId: Long, override val occurredAt: Long, val fold: ReceiptFold) : Adjustment
        data class ReceiptMatch(override val sequenceId: Long, override val occurredAt: Long, val fold: ReceiptMatchFold) : Adjustment
        data class ReceiptMatchUndo(override val sequenceId: Long, override val occurredAt: Long, val fold: ReceiptMatchUndoFold) : Adjustment
        data class JobSettlement(override val sequenceId: Long, override val occurredAt: Long, val fold: JobSettlementFold) : Adjustment
        data class JobOfferPay(override val sequenceId: Long, override val occurredAt: Long, val fold: JobOfferPayFold) : Adjustment
        data class OfferTieAnswer(override val sequenceId: Long, override val occurredAt: Long, val fold: OfferTieAnswerFold) : Adjustment
        data class OfferTieUndo(override val sequenceId: Long, override val occurredAt: Long, val fold: OfferTieUndoFold) : Adjustment
    }

    /** A #159 store-resolution trigger carrying its source event's [sequenceId] for the seq-ordered
     *  in-transaction apply (M1). */
    private data class ResolutionTask(val sequenceId: Long, val resolution: StoreResolution)

    // ── Version rebuild ─────────────────────────────────────────────────

    private suspend fun rebuildIfVersionChanged() {
        val state = analyticsDao.getWatermark() ?: return // no watermark yet → first fold is the backfill
        if (state.projectorVersion == PROJECTOR_VERSION) return
        Timber.tag(TAG).i(
            "projector version %d→%d: wiping records and refolding the log",
            state.projectorVersion, PROJECTOR_VERSION,
        )
        // Set before the wipe; the caller's clearingRebuildFlag clears it once a drain completes.
        rebuildingFlag.value = true
        db.withTransaction {
            ledgerDao.deleteAllExpenses()
            ledgerDao.deleteAllFuel()
            analyticsDao.deleteAllDeliveries()
            analyticsDao.deleteAllSessions()
            analyticsDao.deleteAllOffers()
            // #159 F8: the wipe MUST also clear the store tables, or stale `stores` first-observed fields
            // survive the refold and become permanently wrong (the forgotten-edge class the data-safety
            // posture exists to catch). The refold repopulates both from the immutable log.
            analyticsDao.deleteAllStores()
            analyticsDao.deleteAllPickupRecords()
            receiptDao.deleteAll() // #1598: rebuilt from RECEIPT_OBSERVED like every other projection
            db.receiptMatchDao().deleteAll() // #1599: refolded from RECEIPT_MATCHED
            analyticsDao.setWatermark(
                AnalyticsProjectionStateEntity(watermarkSequenceId = 0, projectorVersion = PROJECTOR_VERSION),
            )
        }
    }

    private suspend fun currentWatermark(): Long =
        analyticsDao.getWatermark()?.watermarkSequenceId ?: 0L

    /**
     * The live economy's operating cost-per-mile — the frozen `CURRENT_FALLBACK` basis only. A
     * `null` here just means this batch's fallback-basis deliveries stamp `CostBasis.NONE` instead
     * (never a wrong cpm); it must NOT swallow cancellation (the drain loop's own rule, `start`
     * above) — only a real DataStore read failure is caught, logged, and degraded to `null`.
     */
    private suspend fun currentCostPerMile(): Double? =
        try {
            appPreferencesRepository.userEconomy.first().operatingCostPerMile
        } catch (e: CancellationException) {
            throw e // cooperative cancellation — never swallow it
        } catch (e: Exception) {
            // No PII: the failure class only, never preference contents.
            Timber.tag(TAG).w(e, "currentCostPerMile: economy read failed; falling back to null cpm")
            null
        }

    // ── Restart-correct context hydration (the record tables ARE the fold state) ──

    private suspend fun hydrate(sessionId: String): SessionFoldContext? =
        analyticsDao.sessionRecord(sessionId)?.let { hydrate(it) }

    /**
     * The one restart-correct context for a stored session row: the row plus the sets and anchors the folds read
     * (delivered and receipted job ids, the last drop's odometer, the last offer's frozen cost basis). Every DB load
     * goes through here, the inferred close included (#1517), so a fold sees the same context whichever path loaded it.
     *
     * A lost or corrupt `legStateJson` decodes to an empty [LegState]: pending legs and job budgets are gone, so miles
     * recover only from readings seen after the loss. The minutes high-water is restored from the machine rows, so time
     * a stored completion already received is never allocated again.
     */
    private suspend fun hydrate(session: SessionRecordEntity): SessionFoldContext {
        val sessionId = session.sessionId
        val decoded = LegStateCodec.decode(session.legStateJson)
        val legState = if (decoded.completionHighWater != null) decoded else {
            decoded.copy(completionHighWater = analyticsDao.machineCompletionHighWaterInSession(sessionId))
        }
        return session.toContext(
            deliveredJobIds = analyticsDao.deliveredJobIdsInSession(sessionId).toSet(),
            receiptedJobIds = analyticsDao.receiptedJobIdsInSession(sessionId).toSet(),
            prevDropOdometer = analyticsDao.lastMachineCompletionOdometerInSession(sessionId),
            lastEvaluatedCostPerMile = analyticsDao.lastOfferCostPerMileInSession(sessionId),
            lastEvaluatedFuelPerMile = analyticsDao.lastOfferFuelPerMileInSession(sessionId),
            lastEvaluatedNonFuelPerMile = analyticsDao.lastOfferNonFuelPerMileInSession(sessionId),
            legState = legState,
        )
    }

    /**
     * Close every still-open session for [fresh]'s platform except [fresh] itself — the
     * crash-orphaned dash whose DASH_STOP never fired, ended by the next dash. Handles both the
     * in-batch open contexts and the DB rows a prior batch left open. Its endedAt/lastOdometer stay
     * honest (they were advanced while it lived), so its duration/miles remain meaningful.
     */
    private suspend fun inferredCloseOpenSessions(
        fresh: SessionFoldContext,
        contexts: HashMap<String, SessionFoldContext>,
        touched: LinkedHashSet<String>,
        resolutions: ArrayList<ResolutionTask>,
        triggerSequenceId: Long,
    ) {
        // Collect the newly inferred-closed sessions from both sources, then emit their resolutions in a
        // deterministic order (FIX 10): all these tasks share the DASH_START's triggerSequenceId, so the
        // transaction's stable `sortedBy { sequenceId }` would otherwise preserve HashMap/query iteration
        // order among them — non-deterministic between incremental fold and refold. Sorting by sessionId
        // pins it.
        val inferred = ArrayList<Pair<String, String>>() // sessionId → platformWire
        // In-batch open contexts on the same platform.
        for (ctx in contexts.values.toList()) {
            if (ctx.sessionId == fresh.sessionId || ctx.platform != fresh.platform || ctx.endedAt != null) continue
            contexts[ctx.sessionId] = ctx.copy(endedAt = ctx.lastEventAt, endSource = INFERRED)
            touched += ctx.sessionId
            inferred += ctx.sessionId to ctx.platform.wire
        }
        // DB rows still open for this platform, not already handled in this batch.
        for (row in analyticsDao.openSessions(fresh.platform.wire)) {
            if (row.sessionId == fresh.sessionId || contexts.containsKey(row.sessionId)) continue
            contexts[row.sessionId] = hydrate(row).copy(endedAt = row.lastEventAt, endSource = INFERRED)
            touched += row.sessionId
            inferred += row.sessionId to fresh.platform.wire
        }
        inferred.sortedBy { it.first }.forEach { (sessionId, platformWire) ->
            resolutions += inferredResolution(sessionId, platformWire, triggerSequenceId)
        }
    }

    /** #159 F3: an inferred session close is a store-resolution trigger too (session-level, jobId null),
     *  carried under the triggering DASH_START's sequenceId for the seq-ordered in-transaction apply. */
    private fun inferredResolution(
        sessionId: String,
        platformWire: String,
        triggerSequenceId: Long,
    ) = ResolutionTask(
        triggerSequenceId,
        StoreResolution(sessionId = sessionId, platform = platformWire, jobId = null, offerHashes = emptyList()),
    )

    // ── Entity ↔ domain mapping (the storage boundary; :domain cannot see :core:database) ──

    private fun SessionFoldContext.toEntity() = SessionRecordEntity(
        sessionId = sessionId,
        platform = platform.wire,
        startedAt = startedAt,
        endedAt = endedAt,
        lastEventAt = lastEventAt,
        endSource = endSource,
        startOdometer = startOdometer,
        lastOdometer = lastOdometer,
        reportedEarnings = reportedEarnings,
        reportOverrideMode = reportOverrideMode,
        reportOverride = reportOverride,
        reportCorrectedAt = reportCorrectedAt,
        milesOverride = milesOverride,
        reportedDurationMillis = reportedDurationMillis,
        offersReceived = offersReceived,
        offersAccepted = offersAccepted,
        offersDeclined = offersDeclined,
        offersTimeout = offersTimeout,
        deliveries = deliveries,
        jobsCompleted = jobsCompleted,
        startSource = startSource,
        // #688 phase B: persist the per-leg accumulator so it survives a batch-boundary rehydration.
        legStateJson = LegStateCodec.encode(legState),
    )

    /** Row to context; every input the row lacks is required, so only [hydrate] builds one. */
    private fun SessionRecordEntity.toContext(
        deliveredJobIds: Set<String>,
        receiptedJobIds: Set<String>,
        prevDropOdometer: Double?,
        lastEvaluatedCostPerMile: Double?,
        lastEvaluatedFuelPerMile: Double?,
        lastEvaluatedNonFuelPerMile: Double?,
        legState: LegState,
    ) = SessionFoldContext(
        sessionId = sessionId,
        platform = Platform.fromWire(platform) ?: Platform.Unknown,
        startedAt = startedAt,
        lastEventAt = lastEventAt,
        endedAt = endedAt,
        endSource = endSource,
        startOdometer = startOdometer,
        lastOdometer = lastOdometer,
        reportedEarnings = reportedEarnings,
        reportOverrideMode = reportOverrideMode,
        reportOverride = reportOverride,
        reportCorrectedAt = reportCorrectedAt,
        milesOverride = milesOverride,
        reportedDurationMillis = reportedDurationMillis,
        offersAccepted = offersAccepted,
        offersDeclined = offersDeclined,
        offersTimeout = offersTimeout,
        deliveries = deliveries,
        deliveredJobIds = deliveredJobIds,
        receiptedJobIds = receiptedJobIds,
        prevDropOdometer = prevDropOdometer,
        lastEvaluatedCostPerMile = lastEvaluatedCostPerMile,
        lastEvaluatedFuelPerMile = lastEvaluatedFuelPerMile,
        lastEvaluatedNonFuelPerMile = lastEvaluatedNonFuelPerMile,
        // `started` rehydrates from the persisted [startSource] marker (#659, retro finding 2) — a
        // real DASH_START stamped it ("interaction"/"recovery"), a placeholder synthesized before its
        // DASH_START (or by a DASH_STOP that arrived first) left it null. This replaces the old
        // `platform != Unknown` heuristic, under which a row synthesized by a real-platform DASH_STOP
        // rehydrated as started and then took the RECOVERY non-clobber arm, keeping a near-zero
        // startedAt. A still-`_unknown` placeholder (startSource null) is NOT started, so the
        // DASH_START that lands in a later batch upgrades it with the real platform/startedAt (F1).
        started = startSource != null,
        startSource = startSource,
        legState = legState,
    )

    private companion object {
        private const val TAG = "Analytics"
        private const val BATCH_SIZE = 500
        private const val INFERRED = "inferred"

        /** Supervised-restart backoff bounds after a drain crash (#430 pattern). */
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 60_000L

        /**
         * Fold-logic version — bump to wipe records + refold the whole log on next start.
         * v2 (#659): frozen fuel/non-fuel per-mile split on delivery_records + estFuel/NonFuelPerMile
         * on offer_records + startSource on session_records — all populated from the immutable log on
         * the refold this bump triggers.
         * v3 (#653): the fold now drops a full-receipt stamp on an already-delivered multi-delivery
         * job as SUSPECT (`PayBasis.SUSPECT_FULL_RECEIPT`, no realizedPay/tip/base) instead of
         * double-counting the period SUM — the refold applies the guard to history.
         * (#650 did NOT bump this: `MANUAL_DELIVERY`/`PAY_ADJUSTMENT` are new event types that cannot
         * exist in already-folded history, so there was nothing to refold — a fresh drain folds them.)
         * v4 (#703): the from-zero refold populates `originalPayBasis` (the first-fold basis, the
         * receipt-evidence hydration anchor) for ALL history — corrections replay after their targets,
         * so first-fold basis is reproduced faithfully, closing the #691 USER_CORRECTED hydration
         * wrinkle for old rows too. This SUPERSEDES #650's "no bump needed" note: the bump is #703's
         * refold requirement, not a corrections one (#688's DELIVERY_ADJUSTMENT is likewise a new event
         * type that can't exist in folded history). Side effect (stated): the refold also re-stamps
         * `CURRENT_FALLBACK` rows against today's economy (`CostBasis` is not rebuild-stable), so those
         * rows' fallback net shifts on the bump — the same behaviour as the v2/v3 bumps. `cashTip`
         * stays null in history (no cash events exist yet).
         * v5 (#159): the from-zero refold populates the new `stores` + `pickup_records` tables and the
         * `delivery_records.storeKey`/`payoutStoreForms` + `offer_records.storeKey`/`linkedJobId`
         * columns for ALL history (rebuild ≡ backfill — the backfill is the first drain). The F8 wipe
         * clears `stores`/`pickup_records` so the refold's first-observed store fields are correct.
         * v6 (#688 phase B): the fold now reads the lifecycle leg-anchor events it previously ignored
         * (PICKUP_ARRIVED/DELIVERY_ARRIVED/DELIVERY_CONFIRMED, and advances the anchor on
         * PICKUP_CONFIRMED/DELIVERY_COMPLETED) and the from-zero refold populates per-drop
         * `milesToStore`/`milesToDropoff` + redistributed `realizedMiles`/`netProfit` on stacked drops
         * from the odometer stamps already in the immutable log — so per-drop net redistributes within a
         * stack while the session total is ~conserved. Phase-A driver edits (`DELIVERY_ADJUSTMENT`)
         * replay after their targets on the refold, so a driver's corrected total survives. Precedented
         * side effect (as v2/v3/v4): `CURRENT_FALLBACK` rows re-stamp against today's economy.
         * v7 (#773): store resolution gains the address-derived running-key FALLBACK — when a receipt is
         * chain-bare (no `(code)`/` - Area` key) the from-zero refold now keys the store off its pickup
         * address's leading street number (`@12125`), so a chain's per-location visits split into distinct
         * `stores`/`storeKey` rows instead of collapsing into one chain-only "location unknown" bucket. The
         * refold re-keys the address-bearing subset of history (pre-#159 folds carry no pickup address, so
         * those stay chain-only — a partial, honest backfill). Purely a projection re-key: `app_events`,
         * every frozen economy column, and pay/net/miles are untouched. Precedented side effect (as
         * v2/v3/v4/v6): the refold also re-stamps `CURRENT_FALLBACK` rows against today's economy.
         * v8 (#810 B2): the from-zero refold re-processes the `JOB_ACCEPT_MISMATCH` tripwire events
         * already in the log (the seq-114 orphan) through the Tier-1 store-evidence join, stamping
         * `offer_records.outcomeResolved = UNASSIGNED_INFERRED` on any single cross-store orphan and
         * leaving the fielded same-store shape NULL (for Tier-2 driver attestation). A new event type
         * (`OFFER_OUTCOME_CORRECTION`) folds on a fresh drain and cannot exist in already-folded history,
         * so the bump exists for the Tier-1 retro-resolve, not the correction. Purely a projection re-key
         * of the new nullable column: `app_events`, every frozen economy column, and pay/net/miles are
         * untouched. Precedented side effect (as v2/v3/v4/v6/v7): the refold also re-stamps
         * `CURRENT_FALLBACK` rows against today's economy.
         * v9 (#887): store resolution now DELETES the `stores` identity row a monotonic key upgrade
         * superseded (address-tier `doordash|cvs|@23530` → receipt-tier `doordash|cvs|3551`) once nothing
         * references it — the fielded 07-27 pull carried 2 such zero-visit phantoms out of 28 rows. The
         * bump exists to HEAL the on-device rows: the orphans are already committed, and the fold is the
         * one mechanism that owns what a `stores` row means, so the established wipe+refold
         * (rebuild ≡ backfill) heals them without adding a second, marker-gated cleanup path. The F8 wipe
         * clears `stores`/`pickup_records`; the refold repopulates them from the immutable log, minus the
         * superseded rows. **Scope: the `stores` table ONLY** — the code change adds nothing but a guarded
         * `DELETE FROM stores`, so every delivery/session/offer/pickup column folds byte-identically.
         * Precedented side effect (as v2/v3/v4/v6/v7/v8): the refold re-stamps `CURRENT_FALLBACK` rows
         * against today's economy.
         * v10 (#1000): `StoreResolutionRunner` no longer discards the exact offer↔job link when a job
         * has NO `pickup_records` row (a blown-through pickup that never confirmed, PICKUP_ARRIVED with
         * no PICKUP_CONFIRMED) — the `DELIVERY_COMPLETED` trigger's own carried offer hashes already
         * prove the link, and the old `pickups.isEmpty()` short-circuit threw it away with the missing
         * anchor. The bump exists to HEAL the on-device 08-08 Zaxbys accept (1-of-5 lifetime offers left
         * unlinked): the refold replays the delivery trigger through the new link-only arm. `storeKey`
         * stays fail-null (no anchor to key with — an offer-form fallback was considered and REJECTED,
         * see the design comment on #1000, fail-null beats fail-wrong). **Scope: `offer_records.
         * linkedJobId` ONLY**, and only for rows the old code left unlinked — every other column, and
         * every already-linked row, folds byte-identically. Precedented side effect (as v2 onward): the
         * refold re-stamps `CURRENT_FALLBACK` rows against today's economy.
         * v11 (#1030): `RecordFolds.reportedEarningsOf` (fold-time normalization — see its KDoc) now reads a
         * DASH_STOP `totalEarnings` of `0.0` as **no report** on every non-summary end source. The
         * stamp side is fixed at the source, but history cannot heal from that: the committed
         * `early_offline` stops carry a literal `"totalEarnings": 0.0` and a refold replays them
         * verbatim, so the bump is what re-stamps the already-committed rows.
         * **Scope: `session_records.reportedEarnings` ONLY** — no frozen economy column moves
         * (`reportedEarnings` is attribution metadata, never an input to `netProfit`/`frozenCostPerMile`),
         * and a summary-screen row folds byte-identically. Precedented side effect (as v2 onward): the
         * refold re-stamps `CURRENT_FALLBACK` rows against today's economy.
         */
        // 12: #1133 — pay-less rows carry −cost as net
        // 13: #254 — backfill single-order provenance and aligned odometer anchors for time learning
        // 14: #1108 — per-job mileage budgets and session completion high-water allocation
        // 15: #1310 — odometerAtArrival from DELIVERY_ARRIVED metadata (backfills readings surviving the bounded map)
        // #1333: v16 refolded cash-only ownership and zero cash as no cash; v17 (S3b) stores a blank
        // expense note as null, so rows projected before the rule are rebuilt too.
        // 18: #1516 — offer_records.offerScope/quoteBasis and delivery/pickup_records.jobOfferHashes for the shift timeline
        // 19: #1517: offer_records.unassignedAt from TASK_UNASSIGNED and delivery_records.sourceOfferSeq from MANUAL_DELIVERY
        // 20: #1733 — an offer whose pay never parsed folds unscored (null est pay figures and score, UNKNOWN quality)
        // 21: #1428 — a legacy PAY_ADJUSTMENT no longer puts pay back onto a SUSPECT_FULL_RECEIPT row
        // 22: #1330 — an unanchored job budget that measured nothing folds UNKNOWN; a float-noise shortfall stays LEG_SUM
        private const val PROJECTOR_VERSION = 22
    }
}
