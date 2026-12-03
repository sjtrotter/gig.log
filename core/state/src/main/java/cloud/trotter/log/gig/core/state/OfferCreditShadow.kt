package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.state.AcceptedOfferEconomics
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.OfferPayFallback
import cloud.trotter.log.gig.domain.state.StoreKeys
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import timber.log.Timber

/**
 * #1493 — the per-offer crediting SHADOW. A job's quote counts once the whole job is judged delivered (#1458).
 * This measures, beside the real figures, what crediting an offer's quote once all of ITS OWN drops are delivered
 * would have done, so a field pull can decide whether to turn it on (add-ons only, or add-ons plus single-drop
 * originals). It writes DEBUG lines, tag `StateMachine`, every one starting [PREFIX]:
 *
 *  - `link:` at each dropoff retire commit (`via=retire`) and at each dropoff the next task screen displaces
 *    (`via=displaced`, `TaskLifecycle`) — the drop's offer when the link is PROVEN, else the reason it is not (the
 *    offer would wait for the whole job);
 *  - `credit:` when such an edge completes every drop of a proven offer — what that offer would credit now, its kind,
 *    and the two variant flags (A: add-ons only; B: add-ons plus single-drop originals; a stacked original is in
 *    neither);
 *  - `write:` at each `DELIVERY_COMPLETED` the close-out sweep (`site=close`) or a PostTask exit (`site=exit`)
 *    emits — the offer share and receipt money that row carries, so the desk can compare the early figure with
 *    the final one and the time each landed. The engine's per-task `effects_fired` key keeps the FIRST emission
 *    for a drop, so the first `write:` line per drop is the one the log holds.
 *
 * **Proof rule.** A drop→offer link counts only when the drop's customer hash equals the customer hash its own
 * pickup recorded AND that pickup is the only one at its store in the job, AND exactly one accepted offer quotes
 * that store as its own (one order there). A same-store link or a drop whose only lineage is the mint stamp
 * ([Task.mintedByOfferHash], a hint, not identity, #997) is unproven. An INCREMENTAL add-on card lists the owned
 * orders beside the new one (#1304), so an offer's OWN orders are its listed orders less the route's earlier orders,
 * subtracted as a multiset: a same-store add-on (`[A]` then `[A, A]`) keeps its own `A`, and the two offers' shared
 * store stays unproven. An offer whose drop count is unknown (neither a card count nor minted placeholders) is
 * unproven too ([Unproven.UNKNOWN_DROP_COUNT]). Known gap: an INCREMENTAL card whose `+N stops` did not parse still
 * mints one fallback placeholder, indistinguishable here from a real count of 1, so such an add-on can log an early
 * credit; the job close's `write:` line shows what was really recorded. Stores compare through
 * [StoreKeys.normalizedChain] (the #159 SSOT).
 *
 * **No state outputs, by construction.** Every function here takes values and returns a value, a string or Unit;
 * none receives a `DecisionSink` or returns a region, so no reducer decision, event, row, effect, key or UI can
 * read the shadow. A failure inside it is caught and logged (a diagnostic never gates the step).
 *
 * **P7.** Lines carry job and task ids, 8-char offer-hash prefixes, cents, counts, enum names and the variant
 * flags. Never a store name or a customer hash.
 *
 * **Recovery.** Replay re-runs the stepper and the effect map over the journalled observations, so a replayed
 * retire or close logs its lines again with the same values. DEBUG firehose only: the desk reads the first line
 * per (job, drop) or (job, offer).
 */
internal object OfferCreditShadow {

    const val PREFIX = "#1493 shadow"
    private const val TAG = "StateMachine"

    enum class OfferKind { ADD_ON, SINGLE_DROP_ORIGINAL, STACKED_ORIGINAL }

    /** Why a drop's link to an offer is not proven, in evaluation order. */
    enum class Unproven {
        /** The drop carries no customer hash. */
        NO_CUSTOMER_HASH,

        /** No pickup of the job recorded the drop's customer; only the mint stamp names an offer. */
        HINT_ONLY,

        /** No pickup of the job recorded the drop's customer, and no mint stamp either. */
        NO_PICKUP_MATCH,

        /** The drop's pickup has no resolved store. */
        PICKUP_STORE_UNRESOLVED,

        /** Another pickup sits at the same store, or two offers (or two orders of one) quote it. */
        SAME_STORE,

        /** No accepted offer quotes the pickup's store as its own. */
        NO_OFFER_AT_STORE,

        /** The drop's customer was picked up at stores of different offers. */
        AMBIGUOUS_OFFER,

        /** The linked offer's drop count is unknown, so "all of its drops delivered" cannot be judged. */
        UNKNOWN_DROP_COUNT,
    }

    /** The delivery edge a `link:` / `credit:` line was logged at. */
    enum class Edge(val wire: String) { RETIRE("retire"), DISPLACED("displaced") }

    /** A drop's link: [offerIndex] into [Job.acceptedOffers] when proven, else [unproven]. */
    data class Link(val offerIndex: Int?, val offerHash: String?, val unproven: Unproven?) {
        val proven: Boolean get() = offerIndex != null
    }

    /** An offer every one of whose own drops is delivered, and what it would credit now. */
    data class OfferCredit(
        val offerIndex: Int,
        val offerHash: String?,
        val kind: OfferKind,
        val amount: Double?,
        val drops: Int,
    ) {
        /** Variant A: add-ons only. */
        val variantA: Boolean get() = kind == OfferKind.ADD_ON

        /** Variant B: add-ons plus single-drop originals. */
        val variantB: Boolean get() = kind != OfferKind.STACKED_ORIGINAL
    }

    // ---------------------------------------------------------------------------------------------
    // The pure functions
    // ---------------------------------------------------------------------------------------------

    /** [drop]'s link to one of [job]'s accepted offers, over the job's mirror, [recentTasks] and [drop] itself. */
    fun link(job: Job, recentTasks: List<Task>, drop: Task): Link = link(job, Pool(job, recentTasks, drop), drop)

    /**
     * The offers a retire of [justRetired] completes: complete with it, and not complete over [recentTasks] alone
     * (the region's record BEFORE the retire appends it). Empty for anything but a dropoff of [job].
     */
    fun completedBy(job: Job, recentTasks: List<Task>, justRetired: Task): List<OfferCredit> {
        if (justRetired.phase != TaskPhase.DROPOFF || justRetired.jobId != job.jobId) return emptyList()
        val before = completeOffers(job, Pool(job, recentTasks, null)).mapTo(HashSet()) { it.offerIndex }
        return completeOffers(job, Pool(job, recentTasks, justRetired)).filter { it.offerIndex !in before }
    }

    /**
     * The `link:` and `credit:` lines for a dropoff leaving the active slot at [at] through [edge] ([recentTasks] is
     * the record before [retired] joins it); empty for anything else.
     */
    fun retireLines(
        job: Job,
        recentTasks: List<Task>,
        retired: Task,
        at: Long,
        edge: Edge = Edge.RETIRE,
    ): List<String> {
        if (retired.phase != TaskPhase.DROPOFF || retired.jobId != job.jobId) return emptyList()
        val found = link(job, recentTasks, retired)
        val head = "$PREFIX link: job=${job.jobId} drop=${retired.taskId} via=${edge.wire}"
        val delivered = retired.isDeliveredEvidenced()
        val linkLine = if (found.proven) {
            "$head proven=true offer=${short(found.offerHash)} delivered=$delivered at=$at"
        } else {
            "$head proven=false reason=${found.unproven?.name} hint=${short(retired.mintedByOfferHash)} " +
                "delivered=$delivered at=$at (would wait for whole job)"
        }
        return listOf(linkLine) + completedBy(job, recentTasks, retired).map { credit ->
            "$PREFIX credit: job=${job.jobId} offer=${short(credit.offerHash)} via=${edge.wire} " +
                "kind=${credit.kind.name} amount=${cents(credit.amount)} drops=${credit.drops} " +
                "variantA=${credit.variantA} variantB=${credit.variantB} at=$at"
        }
    }

    /**
     * The `write:` line for one `DELIVERY_COMPLETED` emission: [offerPay] is the offer-pay decision it carries and
     * [receiptPay] the receipt money it carries (its split share, else the attached receipt's total).
     */
    fun writeLine(
        site: String,
        job: Job?,
        recentTasks: List<Task>,
        task: Task,
        offerPay: OfferPayFallback.Result?,
        receiptPay: Double?,
        at: Long,
    ): String {
        val found = job?.takeIf { task.phase == TaskPhase.DROPOFF && task.jobId == it.jobId }
            ?.let { link(it, recentTasks, task) }
        val linkText = when {
            found == null -> "-"
            found.proven -> short(found.offerHash)
            else -> "unproven:${found.unproven?.name}"
        }
        return "$PREFIX write: site=$site job=${job?.jobId ?: task.jobId} drop=${task.taskId} link=$linkText " +
            "offerShare=${cents(offerPay?.share)} arm=${offerPay?.arm?.name ?: "-"} " +
            "paidFrom=${short(offerPay?.attributedOfferHash)} receipt=${cents(receiptPay)} at=$at"
    }

    // ---------------------------------------------------------------------------------------------
    // The log calls (the only impure part: Timber, DEBUG)
    // ---------------------------------------------------------------------------------------------

    /** Log [retireLines] for a retire commit or a displacement; a no-op without a job. */
    fun logRetire(job: Job?, recentTasks: List<Task>, retired: Task, at: Long, edge: Edge = Edge.RETIRE) {
        if (job == null) return
        guarded { retireLines(job, recentTasks, retired, at, edge).forEach { Timber.tag(TAG).d("%s", it) } }
    }

    /** Log [writeLine] for one emitted completion. */
    fun logWrite(
        site: String,
        job: Job?,
        recentTasks: List<Task>,
        task: Task,
        offerPay: OfferPayFallback.Result?,
        receiptPay: Double?,
        at: Long,
    ) {
        guarded { Timber.tag(TAG).d("%s", writeLine(site, job, recentTasks, task, offerPay, receiptPay, at)) }
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            // The report is as fail-open as the shadow: a failing log sink never reaches the step either.
            runCatching { Timber.tag(TAG).w("%s failed: %s", PREFIX, e.javaClass.simpleName) }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------------

    private fun link(job: Job, pool: Pool, drop: Task): Link {
        val own = ownChains(job.acceptedOffers)
        val hash = drop.customerNameHash ?: pool.hashOf(drop.taskId) ?: return unproven(Unproven.NO_CUSTOMER_HASH)
        val matched = pool.pickupIds.filter { hash in pool.hashes(it) }
        if (matched.isEmpty()) {
            return unproven(if (drop.mintedByOfferHash != null) Unproven.HINT_ONLY else Unproven.NO_PICKUP_MATCH)
        }
        val offers = HashSet<Int>()
        for (pickup in matched) {
            val chain = pool.storeChain(pickup) ?: return unproven(Unproven.PICKUP_STORE_UNRESOLVED)
            if (pool.pickupIds.count { chain in pool.anchorChains(it) } != 1) return unproven(Unproven.SAME_STORE)
            val claimants = own.indices.filter { chain in own[it] }
            if (claimants.isEmpty()) return unproven(Unproven.NO_OFFER_AT_STORE)
            val claimant = claimants.singleOrNull() ?: return unproven(Unproven.SAME_STORE)
            if (own[claimant].count { it == chain } > 1) return unproven(Unproven.SAME_STORE)
            offers += claimant
        }
        val index = offers.singleOrNull() ?: return unproven(Unproven.AMBIGUOUS_OFFER)
        if (requiredDrops(job, pool, index) == null) return unproven(Unproven.UNKNOWN_DROP_COUNT)
        return Link(index, job.acceptedOffers[index].offerHash, unproven = null)
    }

    /**
     * Offers whose own drops are all delivered over [pool]: each own store has exactly one pickup, resolved to it,
     * confirmed and hashed, whose customer has a delivered drop proven to this offer; and at least [requiredDrops]
     * distinct customers delivered.
     */
    private fun completeOffers(job: Job, pool: Pool): List<OfferCredit> {
        val own = ownChains(job.acceptedOffers)
        val linked = pool.deliveredDrops
            .mapNotNull { drop -> link(job, pool, drop).offerIndex?.let { it to drop } }
            .groupBy({ it.first }, { it.second })
        return job.acceptedOffers.indices.mapNotNull { i ->
            val chains = own[i]
            val drops = linked[i].orEmpty()
            if (chains.isEmpty() || chains.size != chains.toSet().size || drops.isEmpty()) return@mapNotNull null
            val dropHashes = drops.mapNotNullTo(HashSet()) { it.customerNameHash ?: pool.hashOf(it.taskId) }
            val covered = chains.all { chain ->
                val pickup = pool.pickupIds.filter { chain in pool.anchorChains(it) }.singleOrNull()
                pickup != null && pool.storeChain(pickup) == chain && pool.confirmed(pickup) &&
                    pool.hashes(pickup).any(dropHashes::contains)
            }
            val offer = job.acceptedOffers[i]
            val required = requiredDrops(job, pool, i) ?: return@mapNotNull null
            if (!covered || dropHashes.size < required) return@mapNotNull null
            OfferCredit(i, offer.offerHash, kindOf(i, offer), offer.payAmount, drops.size)
        }
    }

    /**
     * How many drops offer [index] owns: its card's positive drop count when the card stated one (placeholders are
     * minted per merchant order, so a two-store, one-customer original mints two and must not need two drops), else
     * the dropoff placeholders its accept minted ([Task.mintedByOfferHash], counted here, never used as identity; an
     * INCREMENTAL add-on's count comes from its `+N stops`, #1304). Null when neither is known.
     */
    private fun requiredDrops(job: Job, pool: Pool, index: Int): Int? {
        val offer = job.acceptedOffers[index]
        offer.cardDropoffCount?.takeIf { it > 0 }?.let { return it }
        return offer.offerHash?.let { pool.mintedDrops(it) }?.takeIf { it > 0 }
    }

    /** An add-on is any accept after the job's first, or an INCREMENTAL card; else the card's drop count decides. */
    private fun kindOf(index: Int, offer: AcceptedOfferEconomics): OfferKind = when {
        index > 0 || offer.quoteBasis == OfferQuoteBasis.INCREMENTAL -> OfferKind.ADD_ON
        (offer.cardDropoffCount ?: offer.storeHints.size) == 1 -> OfferKind.SINGLE_DROP_ORIGINAL
        else -> OfferKind.STACKED_ORIGINAL
    }

    /**
     * Each accepted offer's OWN store chains, one per listed order (duplicates kept, so two orders at one store
     * stay visible). An INCREMENTAL card lists the route's earlier orders too (#1304), so it drops ONE listed order
     * per earlier own order at that store — a multiset subtraction, so `[A]` then `[A, A]` leaves the add-on its own
     * `A` and the shared store stays unproven, rather than handing the add-on's customer to the original.
     */
    private fun ownChains(offers: List<AcceptedOfferEconomics>): List<List<String>> {
        val route = HashMap<String, Int>() // chain → own orders the route already holds there
        return offers.map { offer ->
            val chains = offer.storeHints.mapNotNull(::chainOf)
            val own = if (offer.quoteBasis == OfferQuoteBasis.INCREMENTAL) {
                val unmatched = HashMap(route)
                chains.filter { chain ->
                    val left = unmatched[chain] ?: 0
                    if (left > 0) unmatched[chain] = left - 1
                    left == 0
                }
            } else chains
            own.forEach { route[it] = (route[it] ?: 0) + 1 }
            own
        }
    }

    private fun unproven(reason: Unproven) = Link(offerIndex = null, offerHash = null, unproven = reason)

    private fun chainOf(raw: String): String? =
        raw.trim().takeIf { it.isNotEmpty() }?.let { StoreKeys.normalizedChain(it) }?.takeIf { it.isNotEmpty() }

    private fun short(hash: String?): String = hash?.take(8) ?: "-"

    private fun cents(amount: Double?): String = amount?.let { "${Formats.cents(it)}c" } ?: "-"

    /**
     * Every copy of the job's tasks — the mirror, the lifecycle record and the just-retired copy, in that order —
     * minus any task a copy marks unassigned (#752: an abandoned task is neither owed nor delivered). Finished
     * evidence reads the lifecycle record and the just-retired copy only; the mirror never proves a finish.
     */
    private class Pool(job: Job, recentTasks: List<Task>, justRetired: Task?) {
        private val record = recentTasks.filter { it.jobId == job.jobId } +
            listOfNotNull(justRetired?.takeIf { it.jobId == job.jobId })
        private val all: List<Task> = job.tasks + record
        private val copies: Map<String, List<Task>> = all
            .groupBy { it.taskId }
            .filterValues { versions -> versions.none { it.unassignedAt != null } }

        /** Dropoff placeholders [offerHash]'s accept minted, unassigned ones included (they were still owed). */
        fun mintedDrops(offerHash: String): Int = all.asSequence()
            .filter { it.phase == TaskPhase.DROPOFF && it.mintedByOfferHash == offerHash }
            .map { it.taskId }.distinct().count()

        val pickupIds: List<String> = copies.filterValues { it.first().phase == TaskPhase.PICKUP }.keys.toList()

        /** One delivered copy per dropoff (the latest), from the lifecycle record. */
        val deliveredDrops: List<Task> = record
            .filter { it.phase == TaskPhase.DROPOFF && it.taskId in copies && it.isDeliveredEvidenced() }
            .associateBy { it.taskId }.values.toList()

        fun hashes(taskId: String): Set<String> =
            copies[taskId].orEmpty().mapNotNullTo(HashSet()) { it.customerNameHash }

        fun hashOf(taskId: String): String? = copies[taskId].orEmpty().lastOrNull { it.customerNameHash != null }
            ?.customerNameHash

        /** The pickup's resolved store, from its latest copy that has one. */
        fun storeChain(taskId: String): String? = copies[taskId].orEmpty().lastOrNull { it.storeName != null }
            ?.storeName?.let { OfferCreditShadow.chainOf(it) }

        /** Every store the pickup could be at: resolved names and the accept's hint. */
        fun anchorChains(taskId: String): Set<String> = copies[taskId].orEmpty()
            .flatMap { listOfNotNull(it.storeName, it.expectedStoreHint) }
            .mapNotNullTo(HashSet()) { OfferCreditShadow.chainOf(it) }

        fun confirmed(taskId: String): Boolean =
            copies[taskId].orEmpty().any { it.completedAt != null || it.confirmedAt != null }
    }
}
