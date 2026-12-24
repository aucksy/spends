package com.spends.app.data.repo

import androidx.room.withTransaction
import com.spends.app.core.time.DateUtils
import com.spends.app.core.time.RecurrenceMath
import com.spends.app.data.db.SpendsDatabase
import com.spends.app.data.db.entity.RecurringRuleEntity
import com.spends.app.data.importer.DedupeKey
import com.spends.app.domain.model.RecurrenceFreq
import com.spends.app.domain.model.TxnKind
import com.spends.app.domain.model.TxnSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One transaction a rule has just created — everything the "recurring added" notification needs to say
 * WHAT it added (#3), rather than only how many.
 *
 * [expenseId] is what the notification's Edit action opens; [ruleId] is what the transaction screen then
 * offers as "the rule behind this" (#5). Both are real row ids, so a notification acted on days later
 * either lands on the right row or finds nothing — never on a different transaction.
 */
data class MaterializedTxn(
    val expenseId: Long,
    val ruleId: Long,
    /** The rule's merchant — the name the user typed. Null when they never gave one. */
    val name: String?,
    val note: String?,
    val amountMinor: Long,
    val kind: TxnKind,
)

/** Everything needed to create or update a recurring rule (start date is an epoch-millis anchor). */
data class RecurringInput(
    val amountMinor: Long,
    val kind: TxnKind,
    val categoryId: Long,
    val merchant: String?,
    val note: String?,
    val frequency: RecurrenceFreq,
    val intervalCount: Int,
    val startDate: Long,
    // 0 = repeats forever; N>0 = stop after N occurrences total (e.g. an EMI for 12 months) (#8).
    val occurrenceLimit: Int = 0,
    // The instrument the generated transactions are paid with (#6). null = Bank.
    val paymentMethodId: Long? = null,
)

@Singleton
class RecurringRepository @Inject constructor(
    private val db: SpendsDatabase,
    private val expenseRepository: ExpenseRepository,
) {
    private val dao = db.recurringDao()

    // Backfill cap: one pass never creates more than this many catch-up rows for a single rule.
    private val maxCatchUpPerRule = 120

    // Serialises materialisation across its two callers (app-launch hook + daily worker, same
    // process) so they cannot run the read-modify-write concurrently and double-create.
    private val materializeMutex = Mutex()

    fun observeAll(): Flow<List<RecurringRuleEntity>> = dao.observeAll()

    suspend fun getById(id: Long): RecurringRuleEntity? = dao.getById(id)

    suspend fun add(input: RecurringInput): Long {
        val now = DateUtils.nowMillis()
        val startLocal = DateUtils.toLocalDate(input.startDate)
        val rule = RecurringRuleEntity(
            amountMinor = input.amountMinor,
            kind = input.kind,
            categoryId = input.categoryId,
            merchant = input.merchant?.ifBlank { null },
            note = input.note?.ifBlank { null },
            frequency = input.frequency,
            intervalCount = input.intervalCount.coerceAtLeast(1),
            anchorDay = RecurrenceMath.anchorFor(input.frequency, startLocal),
            startDate = input.startDate,
            // A new rule fires on/after its start date; a past start intentionally backfills (capped).
            nextRunAt = DateUtils.startOfDayMillis(startLocal),
            active = true,
            createdAt = now,
            updatedAt = now,
            occurrenceLimit = input.occurrenceLimit.coerceAtLeast(0),
            paymentMethodId = input.paymentMethodId,
        )
        return dao.insert(rule)
    }

    /**
     * Edit a rule. The schedule always rolls FORWARD (never backfills past dates from an edit). When
     * [applyToPast] is true (#5), the already-generated past transactions also get the new value fields
     * (amount / category / merchant / note) — but never their dates (those stay where they landed). When
     * false, only upcoming occurrences carry the change.
     */
    suspend fun update(id: Long, input: RecurringInput, applyToPast: Boolean = false) {
        val existing = dao.getById(id) ?: return
        val now = DateUtils.nowMillis()
        // An untouched start date keeps the rule's own day, even when edited in another time zone.
        val startLocal = if (input.startDate == existing.startDate) startDay(existing) else DateUtils.toLocalDate(input.startDate)
        val interval = input.intervalCount.coerceAtLeast(1)
        val anchor = RecurrenceMath.anchorFor(input.frequency, startLocal)
        // Editing must NOT backfill: roll the schedule forward to the first occurrence on/after today
        // so changing the amount/note of an old rule never re-creates its past occurrences.
        var nextRun = firstRunOnOrAfter(startLocal, DateUtils.toLocalDate(now), input.frequency, interval, anchor)
        // Today's entry may already be in the book. Rolling back onto it would add it a second time (with the
        // new amount), so step past the last day this rule really ran.
        val lastRun = existing.lastRunAt?.let { ruleDay(existing, it) }
        while (lastRun != null && !nextRun.isAfter(lastRun)) {
            nextRun = RecurrenceMath.nextDate(nextRun, input.frequency, interval, anchor)
        }
        // A CAPPED rule that had auto-finished (active=false, occurrenceLimit>0) comes back to life when
        // edited — e.g. raising an EMI from 12 to 18 occurrences. The immediate materializeDue after save
        // self-corrects: it generates any remaining occurrences, or re-finishes the rule if there are none.
        val reactivate = !existing.active && existing.occurrenceLimit > 0
        dao.update(
            existing.copy(
                amountMinor = input.amountMinor,
                kind = input.kind,
                categoryId = input.categoryId,
                merchant = input.merchant?.ifBlank { null },
                note = input.note?.ifBlank { null },
                frequency = input.frequency,
                intervalCount = interval,
                anchorDay = anchor,
                startDate = input.startDate,
                nextRunAt = DateUtils.startOfDayMillis(nextRun),
                active = if (reactivate) true else existing.active,
                updatedAt = now,
                occurrenceLimit = input.occurrenceLimit.coerceAtLeast(0),
                paymentMethodId = input.paymentMethodId,
                // lastRunAt preserved by copy().
            ),
        )
        if (applyToPast) {
            expenseRepository.updateRecurringPast(
                ruleId = id,
                amountMinor = input.amountMinor,
                categoryId = input.categoryId,
                merchant = input.merchant?.ifBlank { null },
                note = input.note?.ifBlank { null },
                paymentMethodId = input.paymentMethodId,
            )
        }
    }

    /**
     * Pause or resume. Resuming carries on from today: the months it was paused are NOT added, because the
     * user paused the rule precisely so they would not be. A rule with a set number of payments keeps its
     * end date (an EMI ends when it ends), so the paused ones are skipped, not moved to the end.
     */
    suspend fun setActive(id: Long, active: Boolean) = db.withTransaction {
        val now = DateUtils.nowMillis()
        val rule = dao.getById(id)
        if (active && rule != null && !rule.active) {
            val next = firstRunOnOrAfter(
                ruleDay(rule, rule.nextRunAt), DateUtils.toLocalDate(now), rule.frequency, rule.intervalCount, rule.anchorDay,
            )
            dao.update(rule.copy(active = true, nextRunAt = DateUtils.startOfDayMillis(next), updatedAt = now))
        } else {
            dao.setActive(id, active, now)
        }
    }

    suspend fun delete(id: Long) = dao.deleteById(id)

    /**
     * Create the real transactions for every active rule that's due (including missed past dates,
     * capped). Idempotent and safe to call from both the launch hook and the daily worker:
     *  - a [materializeMutex] serialises the two callers in-process;
     *  - each rule's create-loop + its nextRunAt advance run in one [db].withTransaction (atomic, so a
     *    mid-loop failure rolls back the whole rule and re-runs cleanly);
     *  - every occurrence carries a [DedupeKey.forRecurring] hash and is skipped if that hash already
     *    exists, so even an errant rewind can never double-create.
     *
     * Returns the occurrences actually created, in creation order — the notification names them (#3), and
     * every other caller just reads `.size`.
     */
    suspend fun materializeDue(now: Long): List<MaterializedTxn> = materializeMutex.withLock {
        val today = DateUtils.toLocalDate(now)
        val cutoff = DateUtils.endOfDayExclusiveMillis(today) // start of tomorrow
        val due = dao.getActiveDueBefore(cutoff)
        val seen = expenseRepository.existingDedupeHashes()
        val created = mutableListOf<MaterializedTxn>()
        for (rule in due) {
            runCatching {
                // Collected per rule and merged only after its transaction COMMITS. A rule's whole
                // create-loop is one transaction, so a mid-loop failure rolls every row of it back —
                // appending as we go would hand the notification transactions that no longer exist, and
                // its Edit button would open an empty editor.
                val fromThisRule = mutableListOf<MaterializedTxn>()
                db.withTransaction {
                    var date = ruleDay(rule, rule.nextRunAt)
                    var last = rule.lastRunAt
                    var guard = 0
                    // For a capped rule (#8), the last allowed date is the Nth occurrence from the start; we
                    // never generate past it, and deactivate the rule once it's behind us.
                    val limitDate = if (rule.occurrenceLimit > 0) nthOccurrenceDate(rule) else null
                    while (!date.isAfter(today) && guard < maxCatchUpPerRule && (limitDate == null || !date.isAfter(limitDate))) {
                        // Stamp at start-of-day so an auto-added recurring item sits at the BASE of its
                        // day — any transaction you enter manually during the day (real wall-clock time)
                        // sorts above it, instead of a fixed noon stamp pinning it over newer entries.
                        val occurredAt = DateUtils.startOfDayMillis(date)
                        val hash = DedupeKey.forRecurring(rule.id, occurredAt, rule.amountMinor, rule.kind)
                        if (seen.add(hash)) {
                            val expenseId = expenseRepository.create(
                                TransactionInput(
                                    amountMinor = rule.amountMinor,
                                    kind = rule.kind,
                                    occurredAt = occurredAt,
                                    merchantRaw = rule.merchant,
                                    note = rule.note,
                                    allocations = listOf(AllocationInput(rule.categoryId, rule.amountMinor)),
                                    source = TxnSource.RECURRING,
                                    dedupeHash = hash,
                                    recurringRuleId = rule.id, // link back for "edit all past" (#5) + counting (#8)
                                    paymentMethodId = rule.paymentMethodId, // pay each occurrence with the rule's instrument (#6)
                                ),
                            )
                            fromThisRule += MaterializedTxn(
                                expenseId = expenseId,
                                ruleId = rule.id,
                                name = rule.merchant?.takeIf { it.isNotBlank() },
                                note = rule.note?.takeIf { it.isNotBlank() },
                                amountMinor = rule.amountMinor,
                                kind = rule.kind,
                            )
                            last = occurredAt
                        }
                        date = RecurrenceMath.nextDate(date, rule.frequency, rule.intervalCount, rule.anchorDay)
                        guard++
                    }
                    // A capped rule whose schedule has advanced beyond its final occurrence is finished — stop it.
                    val finished = limitDate != null && date.isAfter(limitDate)
                    dao.update(
                        rule.copy(
                            nextRunAt = DateUtils.startOfDayMillis(date),
                            lastRunAt = last,
                            active = if (finished) false else rule.active,
                            updatedAt = now,
                        ),
                    )
                }
                created += fromThisRule
            }
        }
        created
    }

    /**
     * The calendar day a stored run time stands for. It is saved as midnight where the phone was that day, so
     * after flying west the same instant reads as 11 PM the day BEFORE, and the entry landed a day early (and,
     * for monthly rules, twice). Just under half a day added puts it back (just under, because very old rules
     * were saved at noon); the anchor settles trips longer than 12 zones.
     */
    private fun ruleDay(rule: RecurringRuleEntity, millis: Long): LocalDate =
        RecurrenceMath.snapToAnchor(DateUtils.toLocalDate(millis + 719L * 60 * 1000), rule.frequency, rule.anchorDay)

    /** The start keeps its time of day, so it is read as it is and then settled by the anchor. */
    private fun startDay(rule: RecurringRuleEntity): LocalDate =
        RecurrenceMath.snapToAnchor(DateUtils.toLocalDate(rule.startDate), rule.frequency, rule.anchorDay)

    /** The date of a capped rule's FINAL (Nth) occurrence = its start stepped (N-1) times by the cadence. */
    private fun nthOccurrenceDate(rule: RecurringRuleEntity): LocalDate {
        var d = startDay(rule)
        repeat((rule.occurrenceLimit - 1).coerceAtLeast(0)) {
            d = RecurrenceMath.nextDate(d, rule.frequency, rule.intervalCount, rule.anchorDay)
        }
        return d
    }

    /** Roll [start] forward by the cadence until it is on/after [today] (no DB writes). */
    private fun firstRunOnOrAfter(
        start: LocalDate,
        today: LocalDate,
        freq: RecurrenceFreq,
        interval: Int,
        anchor: Int,
    ): LocalDate {
        var date = start
        var guard = 0
        while (date.isBefore(today) && guard < 20_000) {
            date = RecurrenceMath.nextDate(date, freq, interval, anchor)
            guard++
        }
        return date
    }
}
