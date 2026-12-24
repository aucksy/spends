package com.spends.app.data.capture

import android.content.Context
import android.net.Uri
import android.provider.Telephony
import androidx.room.withTransaction
import com.spends.app.core.category.IconAssigner
import com.spends.app.core.time.DateUtils
import com.spends.app.data.ai.ConversionOutcome
import com.spends.app.data.ai.CurrencyAi
import com.spends.app.data.db.SpendsDatabase
import com.spends.app.data.demo.DemoMode
import com.spends.app.data.db.entity.IgnoredPatternEntity
import com.spends.app.data.db.entity.MerchantCategoryEntity
import com.spends.app.data.db.entity.PendingCaptureEntity
import com.spends.app.data.repo.AllocationInput
import com.spends.app.data.repo.ExpenseRepository
import com.spends.app.data.repo.PaymentMethodRepository
import com.spends.app.data.repo.TransactionInput
import com.spends.app.domain.model.TxnKind
import com.spends.app.domain.model.TxnSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Review-only bank-SMS capture (PRD §4.1). NOTHING is added automatically:
 *  - **Live** texts surface as an Add/Edit/Ignore notification. "Add" calls [captureReturningId] (the
 *    explicit silent add); "Edit"/tap opens the editor on an unsaved [draftFor] draft and only writes on
 *    Save via [commitDraft]; "Ignore" dismisses. So opening the editor never persists anything (#4).
 *  - **Historical** texts are pulled in via [scanHistory] over a user-chosen date range and land in the
 *    `pending_captures` table — a review queue that never touches balance/analytics until confirmed
 *    (tapping a row opens the editor and only writes on Save via [confirmPendingEdited], #9).
 *
 * Dedup is layered so a re-scan / multipart SMS / a manual entry the user already typed never double up.
 */
@Singleton
class SmsCaptureRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: SpendsDatabase,
    private val expenseRepository: ExpenseRepository,
    private val paymentMethodRepository: PaymentMethodRepository,
    private val currencyAi: CurrencyAi,
) {
    private val categoryDao = db.categoryDao()
    private val expenseDao = db.expenseDao()
    private val pendingDao = db.pendingCaptureDao()
    private val merchantDao = db.merchantCategoryDao()
    private val ignoredPatternDao = db.ignoredPatternDao()

    // Serialises capture so concurrent broadcasts / a scan can't both pass the read-then-insert check.
    private val captureMutex = Mutex()

    /**
     * Outcome of a historical inbox scan.
     *
     * [refusedDemoMode] is its own field rather than a zero count: demo mode refuses to read the inbox at
     * all, and reporting that as `scanned = 0` would render as "there are no messages in that range" —
     * an affirmative lie about the owner's real inbox, from the very code path this round exists to stop
     * conflating opposite facts.
     */
    data class ScanResult(
        val scanned: Int,
        val queued: Int,
        val skippedDuplicate: Int,
        val refusedDemoMode: Boolean = false,
    )

    /**
     * Outcome of a card-discovery inbox scan. [refusedDemoMode] is its own field for the same reason
     * [ScanResult] has one, and learned the same way: collapsing "demo mode declined to look" into the
     * same value as "the inbox could not be read" made a null cursor tell the owner to turn off a mode
     * that wasn't on.
     */
    data class CardScan(val added: Int, val refusedDemoMode: Boolean = false)

    /** A read-only summary of a parsed SMS for the live capture prompt. [dedupeHash] + [relaxedHash] +
     *  [refNumber] let both live paths collapse the SMS + notification twins of one alert into ONE
     *  prompt — including twins whose texts differ only by a lost reference number (Phase 4). */
    data class CapturePreview(
        val amountMinor: Long,
        val kind: TxnKind,
        val title: String,
        val dedupeHash: String,
        val relaxedHash: String,
        val refNumber: String?,
        // The currency the SMS actually named, or null for the ordinary base-currency alert. [preview] is
        // deliberately NOT suspending — it runs on the notification fast path and must never wait on a
        // network call — so no conversion happens here. The prompt therefore shows the alert's OWN
        // currency ("RM250.00"), which is both honest and cheap; conversion happens when the user acts.
        val currencyCode: String? = null,
        /** The shop, only when the alert named one — "Always ignore" is offered only then. */
        val shop: String? = null,
    )

    // ---- Live capture (notification path) ----

    /** Parse only (no DB write) to decide whether to prompt. Null when it isn't a transaction. */
    fun preview(sender: String?, body: String?, receivedAt: Long): CapturePreview? {
        val parsed = SmsParser.parse(sender, body, receivedAt)
        if (parsed.result != SmsParser.Result.TRANSACTION) return null
        val amount = parsed.amountMinor ?: return null
        val kind = parsed.kind ?: return null
        val occurredAt = parsed.occurredAt ?: receivedAt
        return CapturePreview(
            amount, kind, parsed.merchant ?: parsed.institution ?: "Transaction",
            dedupeHash = hashFor(parsed, occurredAt, amount, kind),
            relaxedHash = relaxedHashOf(parsed, occurredAt, amount, kind),
            refNumber = parsed.refNumber,
            currencyCode = parsed.currencyCode,
            shop = parsed.merchant?.takeIf { it.isNotBlank() },
        )
    }

    /** True when this exact capture is already in the ledger or the review queue — callers use it to
     *  skip a redundant live prompt (the DB write paths all re-check under the mutex regardless). */
    suspend fun isKnownHash(hash: String): Boolean =
        hash in expenseDao.allDedupeHashes().toHashSet() || hash in pendingDao.allHashes().toHashSet()

    /** Live notification "Add" (the explicit, silent add): create the ledger transaction. Returns its id. */
    suspend fun captureReturningId(sender: String?, body: String?, receivedAt: Long): Long? = captureMutex.withLock {
        val parsed = SmsParser.parse(sender, body, receivedAt)
        if (parsed.result != SmsParser.Result.TRANSACTION) return@withLock null
        val amount = parsed.amountMinor ?: return@withLock null
        val kind = parsed.kind ?: return@withLock null
        val occurredAt = parsed.occurredAt ?: receivedAt
        val hash = hashFor(parsed, occurredAt, amount, kind)
        val ledgerHashes = expenseDao.allDedupeHashes().toHashSet()
        if (hash in ledgerHashes) return@withLock null // already in the ledger
        // Twin guard (Phase 4): this path is currently unreachable (the prompt lost its silent "Add"
        // action), but if it ever returns it must not re-open the ref-loss twin hole — a committed
        // ref-less twin stores exactly this parse's relaxed hash.
        if (relaxedHashOf(parsed, occurredAt, amount, kind).let { it != hash && it in ledgerHashes }) {
            return@withLock null
        }
        // Exact learned matches only — this one-tap add commits with zero review.
        val categoryId = resolveCategory(parsed, kind, allowFuzzy = false)
        // Silent one-tap "Add" (no editor): tag by last4 only — the PRECISE match. The looser bank-name
        // fallback is deliberately confined to the review editor (#3), where the user can see + correct it,
        // so a same-bank non-card debit is never silently mis-attributed to a card here.
        val pmId = paymentMethodRepository.matchConfirmedByLast4(parsed.last4)
        val fx = resolveFx(parsed, amount, occurredAt)
        // A foreign amount we could not convert must NOT take this path. Everything else here commits
        // straight to the ledger with no review, and committing a ringgit number into a rupee ledger is
        // precisely the money bug multi-currency exists to prevent. Returning null DECLINES the silent add;
        // it does not itself queue anything (the review queue is written by queueForReview / the scan), so
        // do not read this as "queued here" — an earlier comment did, and it was wrong.
        if (fx.unconverted) return@withLock null
        // Live, user-confirmed captures are tagged NOTIFICATION (a deliberate add) — distinct from the
        // bulk historical scan (SMS) so the hide/delete-bulk controls never touch these (#11).
        createLedgerTxn(
            fx.minor, kind, occurredAt, parsed.merchant, categoryId, hash, TxnSource.NOTIFICATION, pmId,
            note = learnedNoteFor(parsed.merchant),
            fx = fx,
        )
    }

    /**
     * Parse a live SMS into an UNSAVED draft for the editor (notification "Edit"/tap). Writes NOTHING —
     * the transaction is created only when the user Saves, via [commitDraft] (#4). Null when not a txn.
     * [sourceApp] = the watched app's package for a listener-sourced prompt (Phase 4), null for SMS.
     */
    suspend fun draftFor(sender: String?, body: String?, receivedAt: Long, sourceApp: String? = null): CaptureDraft? {
        val parsed = SmsParser.parse(sender, body, receivedAt)
        if (parsed.result != SmsParser.Result.TRANSACTION) return null
        val amount = parsed.amountMinor ?: return null
        val kind = parsed.kind ?: return null
        val occurredAt = parsed.occurredAt ?: receivedAt
        // Convert before the editor opens, so "Paid RM250" pre-fills as the base-currency figure rather
        // than as 250 of whatever the books are in. When conversion isn't possible the raw foreign number
        // is carried instead and [CaptureDraft.fxCurrency] tells the editor to say so — the user is
        // standing in front of the amount field either way, which is why this path can afford to be
        // lenient where the no-editor commit paths refuse outright.
        val fx = resolveFx(parsed, amount, occurredAt)
        return CaptureDraft(
            amountMinor = fx.minor,
            kind = kind,
            // Fuzzy allowed: everything here lands in the editor for the user to review before Save.
            categoryId = resolveCategory(parsed, kind, allowFuzzy = true),
            merchant = parsed.merchant?.ifBlank { null },
            // The note the user last gave this merchant, pre-filled for review (editable before Save).
            note = learnedNoteFor(parsed.merchant, allowFuzzy = true),
            occurredAt = occurredAt,
            dedupeHash = hashFor(parsed, occurredAt, amount, kind),
            relaxedHash = relaxedHashOf(parsed, occurredAt, amount, kind),
            fromNotification = sourceApp != null,
            // Pre-match the instrument so the editor's "Paid with" is filled in for review (#3).
            paymentMethodId = paymentMethodRepository.matchInstrument(parsed.last4, parsed.institution, parsed.channel),
            fxCurrency = fx.currency,
            fxAmountMinor = fx.originalMinor,
            fxRateMicros = fx.rateMicros,
        )
    }

    /** Save an edited live-capture draft to the ledger (explicit Save). Tags NOTIFICATION + the dedupe
     *  hash. [relaxedHash] (when the draft carries one, Phase 4) additionally blocks the ref-loss twin:
     *  if the ledger already holds a row stored under exactly that relaxed hash, this same transaction
     *  was committed from its ref-less notification twin — exact match, never a distinct transaction. */
    suspend fun commitDraft(
        amountMinor: Long,
        kind: TxnKind,
        categoryId: Long,
        merchant: String?,
        note: String?,
        occurredAt: Long,
        dedupeHash: String,
        paymentMethodId: Long? = null,
        relaxedHash: String? = null,
        fromNotification: Boolean = false,
        fx: Fx? = null,
        rememberNote: Boolean? = null,
    ): Long = captureMutex.withLock {
        // Same guard the silent "Add" path has: never double-count an SMS already in the ledger (e.g. a
        // re-delivered alert, or one the user already added). Returns a sentinel; the editor only needs
        // to know Save finished — it ignores the id.
        val ledgerHashes = expenseDao.allDedupeHashes().toHashSet()
        if (dedupeHash in ledgerHashes) return@withLock -1L
        if (relaxedHash != null && relaxedHash != dedupeHash && relaxedHash in ledgerHashes) return@withLock -1L
        // Ref-less NOTIFICATION draft (relaxedHash == dedupeHash): its with-ref SMS twin stores an
        // unknowable hash, so the coarse day|amount|kind ledger check is the only handle — mirrors
        // twinAlreadyCommitted's ref-less branch and, like it, never touches the pure-SMS flow.
        if (relaxedHash != null && relaxedHash == dedupeHash && fromNotification &&
            ledgerHasDayAmountKind(occurredAt, amountMinor, kind)
        ) {
            return@withLock -1L
        }
        val newId = expenseRepository.create(
            TransactionInput(
                amountMinor = amountMinor,
                kind = kind,
                occurredAt = occurredAt,
                merchantRaw = merchant?.ifBlank { null },
                note = note?.ifBlank { null },
                allocations = listOf(AllocationInput(categoryId, amountMinor)),
                paymentMethodId = paymentMethodId,
                source = TxnSource.NOTIFICATION,
                dedupeHash = dedupeHash,
                parseConfidence = 100,
                // Rate = receipt, origin = fact — same split as confirmPendingEdited, and for the same
                // reason. This is the LIVE path: notification → "Review & Add" → Save, which is the
                // journey the whole feature exists for. Dropping the origin here meant that a ringgit
                // alert arriving with no signal to convert it could be saved as an ordinary rupee row
                // with nothing left on it to show it had ever been ringgit.
                fxCurrency = fx?.currency,
                fxAmountMinor = fx?.originalMinor,
                fxRateMicros = fx?.rateMicros?.takeIf { amountMinor == fx.minor },
            ),
        )
        // The user saw + saved the note field here, so their note (or a deliberate clear) is learned too.
        learnMerchantCategory(merchant?.ifBlank { null }, categoryId, note, replaceNote = true, rememberNote = rememberNote)
        newId
    }

    // ---- Review queue (pending captures) ----

    fun observePending(): Flow<List<PendingCaptureEntity>> = pendingDao.observeAll()
    fun observePendingCount(): Flow<Int> = pendingDao.observeCount()

    /** #7: live count of SMS-captured ledger transactions (independent of the review queue). */
    fun observeCapturedCount(): Flow<Int> = expenseDao.observeCapturedCount()

    // ---- Learn from "Ignore" (#7, conservative: suppress the NAG, never lose the transaction) ----

    /**
     * A stable pattern key for an alert: sender header + merchant (or institution) + direction.
     *
     * ⭐**The AMOUNT is deliberately NOT in this key, and used to be.** It made the whole feature dead
     * code: a merchant almost never charges the identical amount three times, so every alert produced its
     * own pattern and every one sat at "ignored once" forever. The owner's own phone had eleven separate
     * rows for two merchants — ₹29,989, ₹29,990, ₹29,995, ₹29,996 … all YES BANK / PHP*FINRELIABLE
     * DIGITE. Suppression could only ever have fired on an exact repeat of the same rupee figure.
     *
     * What a person means by "stop asking me about this" is the SOURCE, not the sum. Keyed on source and
     * direction, those eleven rows collapse to two, which is what the feature was always for.
     *
     * This is only safe because two other things are true: a suppressed alert still lands in the review
     * queue (nothing is ever lost, only the interruption stops), and since v1.66.0 the owner can see every
     * silenced pattern and switch it back on. Without that undo, the amount was acting as an accidental
     * safety catch on a door with no handle on the inside.
     *
     * `|` is stripped from [who] so a key always has exactly two separators — which is what lets the
     * one-time cleanup below identify (and delete) the old four-field keys precisely.
     *
     * Rows are COMPARED through [SilencedAlert.identity], not by this raw text: one bank uses several sender
     * names, and one shop arrives with changing prefixes and numbers, so raw keys kept missing each other.
     */
    private fun ignoreKey(sender: String?, parsed: SmsParser.Parsed): String {
        val header = SenderAllowlist.headerOf(sender) ?: sender?.uppercase() ?: ""
        val who = (
            parsed.merchant?.lowercase()?.trim()?.takeIf { it.isNotBlank() }
                ?: parsed.institution?.lowercase() ?: ""
            ).replace("|", " ").trim()
        return "$header|$who|${parsed.kind?.name ?: ""}"
    }

    /** Every stored row that stands for the same shop + bank + direction as [key]. */
    private suspend fun sameIgnoreRows(key: String): List<IgnoredPatternEntity> {
        val identity = SilencedAlert.identity(key)
        return ignoredPatternDao.getAllOnce().filter { SilencedAlert.identity(it.patternKey) == identity }
    }

    /**
     * The user tapped "Ignore" (or, with [always], "Always ignore"). Two separate things happen:
     *  - this exact alert is remembered in [IgnoredAlerts], so no repost can ever ask about it again;
     *  - the shop's count goes up. At [IGNORE_SUPPRESS_THRESHOLD] — or at once with [always] — Spends stops
     *    asking about that shop and puts its later payments quietly in the review list.
     */
    suspend fun recordIgnore(sender: String?, body: String?, receivedAt: Long, always: Boolean = false) {
        val parsed = SmsParser.parse(sender, body, receivedAt)
        val amount = parsed.amountMinor
        val kind = parsed.kind
        if (parsed.result != SmsParser.Result.TRANSACTION || amount == null || kind == null || body == null) return
        val occurredAt = parsed.occurredAt ?: receivedAt
        // Before the lock on purpose: a running scan can hold it longer than Android lets this broadcast live.
        IgnoredAlerts.add(
            context, hashFor(parsed, occurredAt, amount, kind), relaxedHashOf(parsed, occurredAt, amount, kind), body,
        )
        val key = ignoreKey(sender, parsed)
        captureMutex.withLock {
            val rows = sameIgnoreRows(key)
            val count = rows.sumOf { it.ignoreCount } + 1
            val newCount = if (always) maxOf(count, IGNORE_SUPPRESS_THRESHOLD) else count
            db.withTransaction {
                rows.forEach { ignoredPatternDao.deleteByKey(it.patternKey) } // one row per shop from here on
                ignoredPatternDao.upsert(IgnoredPatternEntity(key, newCount, DateUtils.nowMillis()))
            }
        }
    }

    /** Did the user already tap Ignore on this alert, or on one that may be its twin? */
    fun ignoredBefore(preview: CapturePreview, body: String): IgnoredAlerts.Match =
        IgnoredAlerts.find(context, preview.dedupeHash, preview.relaxedHash, body)

    /** True once this shop has been ignored enough times to stop posting its live alert (#7). */
    suspend fun isPatternSuppressed(sender: String?, body: String?, receivedAt: Long): Boolean {
        val parsed = SmsParser.parse(sender, body, receivedAt)
        if (parsed.result != SmsParser.Result.TRANSACTION) return false
        return sameIgnoreRows(ignoreKey(sender, parsed)).any { SilencedAlert.decode(it).isSilenced }
    }

    /**
     * Every ignore pattern on this phone, decoded for display — the ones already silenced AND the ones
     * part-way there, because "ignored twice" is the only warning the owner will ever get before an
     * alert goes quiet for good.
     */
    fun observeSilencedAlerts(): Flow<List<SilencedAlert>> =
        ignoredPatternDao.observeAll().map { rows -> rows.map { SilencedAlert.decode(it) } }

    /** Live count of alerts that have gone quiet — drives the settings row's subtitle. */
    fun observeSilencedCount(): Flow<Int> = observeSilencedAlerts().map { all -> all.count { it.isSilenced } }

    /**
     * Un-silence one pattern: the row is DELETED rather than decremented, so the next ignore starts a
     * fresh count of one. Decrementing to threshold-minus-one would re-silence on the very next ignore,
     * which is the opposite of what "start asking me again" means.
     */
    suspend fun unsilenceAlert(patternKey: String) =
        sameIgnoreRows(patternKey).forEach { ignoredPatternDao.deleteByKey(it.patternKey) }

    /** Un-silence everything — the "start asking me about all of them again" escape hatch. */
    suspend fun unsilenceAllAlerts() = ignoredPatternDao.deleteAll()

    /**
     * Delete the pre-v1.69.0 keys that carried the amount. They can never match a lookup again, and
     * nothing is lost by dropping them: because the amount was in the key, not one of them had reached
     * the suppression threshold — every single row was stuck at "ignored once" or "twice", which is the
     * very bug being fixed. Idempotent, so it can run on every visit to the screen.
     */
    suspend fun purgeLegacyIgnorePatterns(): Int = ignoredPatternDao.deleteLegacy()

    /**
     * Silently drop a parsed SMS into the review queue (#7) — used when its alert is suppressed, so a
     * suppressed-but-genuine transaction is still reviewable and NEVER lost. Skips anything already in the
     * ledger or queue (dedupe hash). Returns the queued row id, or null if not a txn / already known.
     *
     * [sourceApp] is set only for notification captures (the watched app's package, Phase 4); those rows
     * additionally pass the relaxed no-ref duplicate check — a notification that lost its reference
     * number must not re-queue a transaction the SMS twin already delivered under a different hash.
     */
    suspend fun queueForReview(sender: String?, body: String?, receivedAt: Long, sourceApp: String? = null): Long? =
        captureMutex.withLock {
            val parsed = SmsParser.parse(sender, body, receivedAt)
            if (parsed.result != SmsParser.Result.TRANSACTION) return@withLock null
            val amount = parsed.amountMinor ?: return@withLock null
            val kind = parsed.kind ?: return@withLock null
            val occurredAt = parsed.occurredAt ?: receivedAt
            val hash = hashFor(parsed, occurredAt, amount, kind)
            if (hash in expenseDao.allDedupeHashes().toHashSet()) return@withLock null
            if (hash in pendingDao.allHashes().toHashSet()) return@withLock null
            if (sourceApp != null && relaxedNoRefDuplicate(parsed, occurredAt, amount, kind)) return@withLock null
            // Twin upgrade: inserting a WITH-ref capture removes any ref-less twin already queued (a
            // row whose stored hash equals this capture's relaxed hash IS that twin — exact match, no
            // false positives) so one payment never shows as two review rows.
            if (parsed.refNumber != null) {
                val relaxed = relaxedHashOf(parsed, occurredAt, amount, kind)
                pendingDao.getAllOnce().filter { it.dedupeHash == relaxed }.forEach { pendingDao.deleteById(it.id) }
            }
            // Fuzzy allowed: a queued row is a review surface (card + editor) before anything commits.
            val categoryId = resolveCategory(parsed, kind, allowFuzzy = true)
            // Convert AFTER the dedupe checks, not before: the hash is built from the amount as PARSED, so
            // the same alert hashes identically whether or not a conversion succeeded this time. Hashing
            // the converted figure would let a rate that moved between two deliveries of one alert produce
            // two different hashes — and therefore two review rows for one payment.
            val fx = resolveFx(parsed, amount, occurredAt)
            pendingDao.insert(
                PendingCaptureEntity(
                    amountMinor = fx.minor,
                    kind = kind,
                    occurredAt = occurredAt,
                    merchant = parsed.merchant?.ifBlank { null },
                    last4 = parsed.last4,
                    institution = parsed.institution,
                    categoryId = categoryId,
                    parseConfidence = parsed.confidence,
                    dedupeHash = hash,
                    receivedAt = receivedAt,
                    createdAt = DateUtils.nowMillis(),
                    rawBody = body,
                    sender = sender,
                    sourceApp = sourceApp,
                    fxCurrency = fx.currency,
                    fxAmountMinor = fx.originalMinor,
                    fxRateMicros = fx.rateMicros,
                ),
            ).takeIf { it != -1L }
        }

    // ---- Notification capture (Phase 4) ----

    /** What the listener should do with one notification message. */
    enum class NotificationDecision { NOT_TRANSACTION, DUPLICATE, IGNORED_BEFORE, QUEUED, PROMPT }

    data class NotificationOutcome(val decision: NotificationDecision, val preview: CapturePreview? = null)

    /**
     * Decide + act on one message pulled from a watched app's notification. Review-only, exactly like
     * SMS: the outcome is either a heads-up prompt (PROMPT — the caller posts it; nothing written), a
     * silent queue row (QUEUED — suppressed pattern or a no-prompt sweep), or a skip. Dedupe layers:
     * exact hash vs ledger + queue, then the relaxed no-ref check (see [queueForReview]). Checks here
     * are advisory/fast; every write path re-verifies under the capture mutex.
     */
    suspend fun handleNotificationAlert(
        sender: String?,
        body: String?,
        timestamp: Long,
        sourceApp: String,
        canPrompt: Boolean,
    ): NotificationOutcome {
        val parsed = SmsParser.parse(sender, body, timestamp)
        if (parsed.result != SmsParser.Result.TRANSACTION) return NotificationOutcome(NotificationDecision.NOT_TRANSACTION)
        val amount = parsed.amountMinor ?: return NotificationOutcome(NotificationDecision.NOT_TRANSACTION)
        val kind = parsed.kind ?: return NotificationOutcome(NotificationDecision.NOT_TRANSACTION)
        val occurredAt = parsed.occurredAt ?: timestamp
        val hash = hashFor(parsed, occurredAt, amount, kind)
        if (isKnownHash(hash)) return NotificationOutcome(NotificationDecision.DUPLICATE)
        if (relaxedNoRefDuplicate(parsed, occurredAt, amount, kind)) return NotificationOutcome(NotificationDecision.DUPLICATE)
        // With-ref incoming whose REF-LESS twin was already committed: the ledger holds a row stored
        // under exactly this capture's relaxed hash. Exact match — never skips a distinct transaction.
        if (parsed.refNumber != null &&
            relaxedHashOf(parsed, occurredAt, amount, kind) in expenseDao.allDedupeHashes().toHashSet()
        ) {
            return NotificationOutcome(NotificationDecision.DUPLICATE)
        }
        val preview = preview(sender, body, timestamp) ?: return NotificationOutcome(NotificationDecision.NOT_TRANSACTION)
        // The user already said no to this very payment. Not asked again, and not queued either.
        val ignored = ignoredBefore(preview, body.orEmpty())
        if (ignored == IgnoredAlerts.Match.SAME) return NotificationOutcome(NotificationDecision.IGNORED_BEFORE)
        if (canPrompt && ignored == IgnoredAlerts.Match.NONE && !isPatternSuppressed(sender, body, timestamp)) {
            return NotificationOutcome(NotificationDecision.PROMPT, preview)
        }
        val queued = queueForReview(sender, body, timestamp, sourceApp)
        return NotificationOutcome(if (queued != null) NotificationDecision.QUEUED else NotificationDecision.DUPLICATE)
    }

    /**
     * The no-ref safety net (Phase 4): a notification twin can carry slightly less text than the SMS
     * and lose the reference number — then its hash differs and exact dedupe misses. When the incoming
     * parse has NO ref, treat a same-day + same-amount + same-kind row (ledger, any source, or queue)
     * as the same transaction and skip. Deliberately conservative toward never double-counting (the
     * same day|amount|kind key the scan already uses against manual entries); a parse WITH a ref is
     * never skipped this way — same-day equal-amount repeat purchases carry distinct refs.
     */
    private suspend fun relaxedNoRefDuplicate(parsed: SmsParser.Parsed, occurredAt: Long, amount: Long, kind: TxnKind): Boolean {
        if (parsed.refNumber != null) return false
        if (ledgerHasDayAmountKind(occurredAt, amount, kind)) return true
        // Queue side is EXACT: same relaxed identity (incl. last4/merchant), so a different-card or
        // different-merchant same-day same-amount capture still queues.
        val relaxed = relaxedHashOf(parsed, occurredAt, amount, kind)
        return pendingDao.getAllOnce().any { relaxedHashOf(it) == relaxed }
    }

    /** Coarse ledger twin check (day|amount|kind, any source, non-deleted) — the scan's manual-entry
     *  dedupe stance applied to ref-less captures. */
    private suspend fun ledgerHasDayAmountKind(occurredAt: Long, amount: Long, kind: TxnKind): Boolean {
        val key = manualKey(occurredAt, amount, kind)
        return expenseDao.getAllExpensesOnce()
            .any { it.deletedAt == null && manualKey(it.occurredAt, it.amountMinor, it.kind) == key }
    }

    /**
     * Scan the SMS inbox for [startMillis, endExclusiveMillis) and queue every parseable transaction
     * for review. Skips anything already in the ledger or queue (dedupe hash) AND anything that would
     * duplicate one of the user's own manual/imported entries (same day + amount + kind) — the exact
     * bug that made enabling capture double the manual transactions.
     *
     * **Returns null when the inbox could not be READ** (the content query came back null). That is a
     * different fact from an empty range and must not be reported as one: `query` returning null does
     * not throw, so without this the caller's `runCatching{}.getOrNull()` could never see it and "I
     * couldn't read your inbox" rendered as "your inbox is empty" — the same conflation, inverted.
     */
    suspend fun scanHistory(startMillis: Long, endExclusiveMillis: Long, maxMessages: Int = 8000): ScanResult? =
        withContext(Dispatchers.IO) {
            // Demo mode: this reads the REAL inbox. Queuing genuine bank alerts — raw bodies, balances,
            // card digits — into the demo sandbox would both display them on screen mid-demo and destroy
            // them at the next reset. Refuse; the messages stay in the inbox for a scan after demo mode.
            if (DemoMode.isEnabled(context)) return@withContext ScanResult(0, 0, 0, refusedDemoMode = true)
            captureMutex.withLock {
                val seenHashes = (expenseDao.allDedupeHashes() + pendingDao.allHashes()).toHashSet()
                val liveExpenses = expenseDao.getAllExpensesOnce().filter { it.deletedAt == null }
                // Keys of the user's OWN (non-captured) transactions, so a scan never re-queues them.
                val manualKeys = liveExpenses
                    .filter { it.source != TxnSource.SMS }
                    .mapTo(HashSet()) { manualKey(it.occurredAt, it.amountMinor, it.kind) }
                // ⭐The same keys for EVERY live row, including previously scan-added ones. Used only for
                // messages with no last4, where the dedupe hash falls back to the MERCHANT string: improving
                // merchant extraction (as the fraud-trailer fix did) shifts those hashes, so `seenHashes`
                // stops recognising a transaction this very scan already added. Without this net, re-running
                // "Scan past SMS" over an already-scanned range re-queues them, and one "Add all" tap turns
                // review rows into genuinely duplicated ledger transactions. Same conservative day|amount|kind
                // stance `relaxedNoRefDuplicate` already takes for ref-less captures.
                val anySourceKeys = liveExpenses
                    .mapTo(HashSet()) { manualKey(it.occurredAt, it.amountMinor, it.kind) }
                // Texts already waiting in the review list. A better parser gives an old text a new hash; its words
                // do not change.
                val waitingTexts = pendingDao.getAllOnce().mapNotNullTo(HashSet()) { it.rawBody?.trim() }
                // One learned-table read for the whole scan (not one per SMS).
                val learned = normalizedLearned()

                var scanned = 0
                var queued = 0
                var skipped = 0
                val cols = arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE)
                val uri: Uri = Telephony.Sms.Inbox.CONTENT_URI
                val selection = "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} < ?"
                val args = arrayOf(startMillis.toString(), endExclusiveMillis.toString())
                val cursor = context.contentResolver.query(uri, cols, selection, args, "${Telephony.Sms.DATE} DESC")
                    ?: return@withLock null // could not READ the inbox — never report this as "empty"
                cursor.use { c ->
                    val iAddr = c.getColumnIndex(Telephony.Sms.ADDRESS)
                    val iBody = c.getColumnIndex(Telephony.Sms.BODY)
                    val iDate = c.getColumnIndex(Telephony.Sms.DATE)
                    while (c.moveToNext() && scanned < maxMessages) {
                        scanned++
                        val sender = if (iAddr >= 0) c.getString(iAddr) else null
                        val body = if (iBody >= 0) c.getString(iBody) else null
                        val date = if (iDate >= 0) c.getLong(iDate) else DateUtils.nowMillis()
                        val parsed = SmsParser.parse(sender, body, date)
                        if (parsed.result != SmsParser.Result.TRANSACTION) continue
                        val amount = parsed.amountMinor ?: continue
                        val kind = parsed.kind ?: continue
                        val occurredAt = parsed.occurredAt ?: date
                        val hash = hashFor(parsed, occurredAt, amount, kind)
                        val dayKey = manualKey(occurredAt, amount, kind)
                        // A last4-less parse hashes on the merchant, which can drift between releases —
                        // fall back to the coarse day|amount|kind key against rows from ANY source.
                        // Same for a last4 that only today's parser can read: the saved row was hashed without it.
                        val hashMayHaveMoved = parsed.last4 == null || SmsParser.last4IsNewlyRead(body.orEmpty())
                        val coarseKeys = if (hashMayHaveMoved) anySourceKeys else manualKeys
                        if (hash in seenHashes || dayKey in coarseKeys || body.orEmpty().trim() in waitingTexts) {
                            skipped++
                            continue
                        }
                        val categoryId = resolveCategory(parsed, kind, allowFuzzy = true, preloaded = learned)
                        // Same conversion the live path does, and for the same reason: an inbox that
                        // contains ringgit alerts must not queue them as if they were base-currency
                        // amounts. Rates are cached per currency pair, so a scan of thousands of messages
                        // costs one network call per distinct foreign currency, not one per message. The
                        // hash above is built from the amount as PARSED, so conversion cannot affect
                        // dedupe against rows queued on an earlier scan.
                        val fx = resolveFx(parsed, amount, occurredAt)
                        val rowId = pendingDao.insert(
                            PendingCaptureEntity(
                                amountMinor = fx.minor,
                                kind = kind,
                                occurredAt = occurredAt,
                                merchant = parsed.merchant?.ifBlank { null },
                                last4 = parsed.last4,
                                institution = parsed.institution,
                                categoryId = categoryId,
                                parseConfidence = parsed.confidence,
                                dedupeHash = hash,
                                receivedAt = date,
                                createdAt = DateUtils.nowMillis(),
                                rawBody = body, // #10/#12: keep the source SMS for View-SMS + search
                                sender = sender,
                                fxCurrency = fx.currency,
                                fxAmountMinor = fx.originalMinor,
                                fxRateMicros = fx.rateMicros,
                            ),
                        )
                        if (rowId != -1L) {
                            seenHashes.add(hash)
                            queued++
                        } else {
                            skipped++ // lost the unique-index race
                        }
                    }
                }
                ScanResult(scanned = scanned, queued = queued, skippedDuplicate = skipped)
            }
        }

    /**
     * Scan the SMS inbox for [startMillis, endExclusiveMillis) and PROPOSE the credit cards it finds
     * (a credit-card sender + a parseable last4) as review candidates — the Cards tab "Scan for cards".
     * Never silent: each lands in "Cards to review" for the user to Confirm / Edit / dismiss. Writes
     * NOTHING to the ledger. Returns the count of NEW candidates (existing/dismissed cards are skipped),
     * a [CardScan] flagged [CardScan.refusedDemoMode] when demo mode declined to look, or **null when
     * the inbox could not be READ**.
     *
     * Those last two were one value for exactly one review round, and it produced the same defect the
     * round set out to remove: a null cursor with demo mode OFF told the owner to turn demo mode off.
     * Three causes, three values — matching [scanHistory], which had already learned this.
     */
    suspend fun scanInboxForCards(startMillis: Long, endExclusiveMillis: Long, maxMessages: Int = 8000): CardScan? =
        withContext(Dispatchers.IO) {
            // Same reasoning as scanHistory — this reads the real inbox and would write the user's genuine
            // card last4 + institution into a database that gets deleted.
            //
            // Its own value, not 0 and not null: 0 renders as "No new cards found in SMS" (a statement
            // about an inbox this code refused to open) and null now means "couldn't read it".
            if (DemoMode.isEnabled(context)) return@withContext CardScan(0, refusedDemoMode = true)
            // Serialise with the rest of capture (matching scanHistory) so two scans — or a scan racing
            // another card-discovery — can't both pass discoverCard's read-then-insert check and double-add.
            captureMutex.withLock {
                var added = 0
                // Many banks (Axis, IDFC First, …) issue credit cards under their BANK sender header, so a
                // type-only filter missed them (#7). Accept a dedicated credit-card sender OR a bank-header
                // alert whose body clearly names a "Credit Card". Never silent — each still lands in review.
                val creditCardBodyRe = Regex("credit\\s*card", RegexOption.IGNORE_CASE)
                // A statement-GENERATED alert (#13): the SMS arrives on the day the statement generates, which
                // is the card's billing-day anchor. Requires "is/has been/was generated" near "statement/bill"
                // so a due-date reminder OR a future "will be generated" notice (different days) is not used.
                val statementGeneratedRe = Regex(
                    "(?:e-?statement|statement|bill)\\b.{0,80}?\\b(?:has been|is|was)\\s+generated",
                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
                )
                // last4 -> the day-of-month of each statement-generated SMS; we propose the most common day.
                val statementDays = HashMap<String, MutableList<Int>>()
                val cols = arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE)
                val uri: Uri = Telephony.Sms.Inbox.CONTENT_URI
                val selection = "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} < ?"
                val args = arrayOf(startMillis.toString(), endExclusiveMillis.toString())
                val cursor = context.contentResolver.query(uri, cols, selection, args, "${Telephony.Sms.DATE} DESC")
                    ?: return@withLock null // could not READ the inbox — never report this as "found none"
                cursor.use { c ->
                    val iAddr = c.getColumnIndex(Telephony.Sms.ADDRESS)
                    val iBody = c.getColumnIndex(Telephony.Sms.BODY)
                    val iDate = c.getColumnIndex(Telephony.Sms.DATE)
                    var scanned = 0
                    while (c.moveToNext() && scanned < maxMessages) {
                        scanned++
                        val sender = if (iAddr >= 0) c.getString(iAddr) else null
                        val inst = SenderAllowlist.lookup(sender) ?: continue
                        val body = if (iBody >= 0) c.getString(iBody) else null
                        // A dedicated credit-card sender, OR a BANK-header alert whose body names a "Credit
                        // Card" (Axis/IDFC issue cards under their bank header). Restricted to BANK so wallets
                        // / payment apps (e.g. CRED) don't propose card-named candidates from their messages.
                        val looksLikeCard = inst.type == InstitutionType.CREDIT_CARD ||
                            (inst.type == InstitutionType.BANK && body != null && creditCardBodyRe.containsMatchIn(body))
                        if (!looksLikeCard) {
                            // A bank ACCOUNT alert (money in or out of a/c XX1234) proposes the account itself.
                            if (inst.type == InstitutionType.BANK) {
                                val date = if (iDate >= 0) c.getLong(iDate) else DateUtils.nowMillis()
                                val p = SmsParser.parse(sender, body, date)
                                if (p.channel == SmsParser.Channel.ACCOUNT && p.amountMinor != null &&
                                    paymentMethodRepository.discoverBank(p.last4, inst.name)
                                ) added++
                            }
                            continue
                        }
                        val date = if (iDate >= 0) c.getLong(iDate) else DateUtils.nowMillis()
                        val last4 = SmsParser.parse(sender, body, date).last4 ?: continue
                        if (paymentMethodRepository.discoverCard(last4, inst.name)) added++
                        // #13: record this card's statement-generation day for a billing-day proposal.
                        if (body != null && statementGeneratedRe.containsMatchIn(body)) {
                            statementDays.getOrPut(last4) { mutableListOf() }.add(DateUtils.toLocalDate(date).dayOfMonth)
                        }
                    }
                }
                // Propose the most common statement day per card (#13) — attaches only to cards without a
                // confirmed billing day, and awaits the user's confirm on the Cards screen (never silent).
                statementDays.forEach { (last4, days) ->
                    modeDay(days)?.let { paymentMethodRepository.proposeBillingDay(last4, it) }
                }
                CardScan(added)
            }
        }

    /** The most frequent day in [days]; ties resolve to the smaller day. Null for an empty list (#13). */
    private fun modeDay(days: List<Int>): Int? =
        days.groupingBy { it }.eachCount().entries
            .maxWithOrNull(compareBy({ it.value }, { -it.key }))
            ?.key

    /**
     * True when confirming [p] would re-add money that is already in the ledger (Phase 4 twin
     * guards, checked at EVERY commit): its exact hash is committed; or its REF-LESS twin is
     * committed (the ledger then contains exactly p's relaxed hash — precise, and applied to ALL
     * rows: for a true SMS↔SMS ref-loss twin this CORRECTS v1.52.0, which double-counted); or —
     * for a ref-less notification row only — any same-day|amount|kind ledger row exists (the
     * with-ref twin's hash is unknowable from this side, so the coarse key is the only handle;
     * that looser branch is confined to sourceApp rows to keep the SMS flow's blast radius nil).
     */
    private suspend fun twinAlreadyCommitted(p: PendingCaptureEntity, ledgerHashes: Set<String>): Boolean {
        if (p.dedupeHash in ledgerHashes) return true
        val relaxed = relaxedHashOf(p)
        val refless = p.dedupeHash == relaxed
        if (!refless && relaxed in ledgerHashes) return true
        if (refless && p.sourceApp != null && ledgerHasDayAmountKind(p.occurredAt, p.amountMinor, p.kind)) return true
        return false
    }

    /** Confirm one pending capture into the ledger (optionally overriding the guessed category). */
    suspend fun confirmPending(id: Long, categoryId: Long? = null): Long? = captureMutex.withLock {
        val p = pendingDao.getById(id) ?: return@withLock null
        // This transaction already got committed another way (its live-prompt twin, or its SMS /
        // notification twin under a different hash) → drop the stale row instead of double-adding.
        if (twinAlreadyCommitted(p, expenseDao.allDedupeHashes().toHashSet())) {
            pendingDao.deleteById(id)
            return@withLock null
        }
        // Quick-confirm commits without an editor, so an amount still in a foreign currency has nowhere
        // to be corrected — refuse it here and leave the row queued. The review card routes these to the
        // full editor instead, where the user can see both currencies and set the figure themselves.
        if (p.isUnconvertedForeign) return@withLock null
        val finalCategory = categoryId ?: p.categoryId
        // Quick-confirm (no editor) → precise last4 match only; bank-name fallback is editor-only (#3).
        val pmId = paymentMethodRepository.matchConfirmedByLast4(p.last4)
        // Bulk-scanned confirmations stay TxnSource.SMS so the "hide / delete bulk-captured" controls
        // target exactly these (and not the live NOTIFICATION ones).
        val newId = createLedgerTxn(
            p.amountMinor, p.kind, p.occurredAt, p.merchant, finalCategory, p.dedupeHash, TxnSource.SMS, pmId,
            note = learnedNoteFor(p.merchant),
            fx = p.toFx(),
        )
        // Learn only a DELIBERATE pick (an explicit category passed in). Recording the row's own
        // auto-guess would lock a wrong guess in as if the user chose it.
        if (categoryId != null) learnMerchantCategory(p.merchant, finalCategory)
        pendingDao.deleteById(id)
        newId
    }

    /** Load a queued capture so the editor can prefill from it (review → "Review and Add", #9). */
    suspend fun getPending(id: Long): PendingCaptureEntity? = pendingDao.getById(id)

    /** Re-categorise a queued capture in place — review-only, NEVER writes to the ledger (#9). A hand-pick
     *  here is a deliberate correction (the strongest signal before confirm), so the merchant learns it.
     *  NOTE: currently unreachable from the UI (the review card lost its category control in v0.14 —
     *  corrections go through the full editor); kept correct for when the control returns. */
    suspend fun setPendingCategory(id: Long, categoryId: Long) {
        pendingDao.setCategory(id, categoryId)
        pendingDao.getById(id)?.let { learnMerchantCategory(it.merchant, categoryId) }
    }

    /**
     * Confirm a pending capture the user reviewed/edited in the full editor (#9). Creates the ledger txn
     * from the EDITED values while preserving the capture's TxnSource.SMS tag, its dedupe hash (so a
     * re-scan won't re-queue it), and the merchant→category learning — the three things a plain editor
     * save would drop — then removes the queued row. No-op (null) if the row is already gone.
     *
     * [paymentMethodId] is the instrument the user confirmed/corrected in the review editor (#3): the editor
     * seeds it from the auto-match, so whatever it passes here (including a deliberate null = Bank) wins —
     * we do NOT re-match and override the user's choice.
     */
    suspend fun confirmPendingEdited(
        id: Long,
        amountMinor: Long,
        kind: TxnKind,
        categoryId: Long,
        merchant: String?,
        note: String?,
        occurredAt: Long,
        paymentMethodId: Long? = null,
        rememberNote: Boolean? = null,
    ): Long? = captureMutex.withLock {
        val p = pendingDao.getById(id) ?: return@withLock null
        // Same twin guard as confirmPending: this capture (or its differently-hashed twin) was
        // already committed → remove the stale queue row rather than double-adding the money.
        if (twinAlreadyCommitted(p, expenseDao.allDedupeHashes().toHashSet())) {
            pendingDao.deleteById(id)
            return@withLock null
        }
        val newId = expenseRepository.create(
            TransactionInput(
                amountMinor = amountMinor,
                kind = kind,
                occurredAt = occurredAt,
                merchantRaw = merchant?.ifBlank { null },
                note = note?.ifBlank { null },
                allocations = listOf(AllocationInput(categoryId, amountMinor)),
                paymentMethodId = paymentMethodId,
                source = TxnSource.SMS,
                dedupeHash = p.dedupeHash,
                parseConfidence = 100,
                // Two different things are stored here, and conflating them lost the more important one.
                //
                // The RATE is a receipt: it explains how the stored figure was reached, so it survives only
                // while the user leaves that figure alone. Type your own amount and the rate no longer
                // explains it, so it is dropped — the same rule ExpenseRepository.update applies later.
                //
                // The ORIGIN (which currency the alert was in, and how much) is a FACT about the message.
                // It is true whatever the user types, and it is the only record that this row began life as
                // RM250 rather than ₹250. It used to be dropped alongside the rate, which meant an alert
                // that could not be converted — no key, no signal, exactly the traveller's case — could be
                // saved from the editor in one tap and become indistinguishable from a genuine rupee entry.
                // It is now kept unconditionally whenever the capture had a foreign currency.
                fxCurrency = p.fxCurrency,
                fxAmountMinor = p.fxAmountMinor,
                fxRateMicros = p.fxRateMicros.takeIf { amountMinor == p.amountMinor },
            ),
        )
        // Full-editor confirm: the user saw + saved the note field, so it's learned (a clear clears).
        // Shop box cleared: the screen says the note is not remembered, so only the category is learned.
        learnMerchantCategory(
            merchant?.ifBlank { null } ?: p.merchant, categoryId, note,
            replaceNote = !merchant.isNullOrBlank(), rememberNote = rememberNote,
        )
        pendingDao.deleteById(id)
        newId
    }

    /** Confirm every pending capture as-is. Returns the number added. */
    suspend fun confirmAllPending(): Int = captureMutex.withLock {
        val all = pendingDao.getAllOnce()
        var added = 0
        // ONE transaction: a mid-loop crash commits NOTHING (every row stays queued) instead of
        // leaving rows both added and still queued, where a retry would double the money. The hash
        // guard additionally skips anything an earlier partial run already committed, and the Phase 4
        // twin guards (relaxed hash + coarse day-key, mirroring twinAlreadyCommitted but with the
        // ledger read ONCE) keep a ref-loss SMS+notification twin pair from committing twice.
        db.withTransaction {
            val committed = expenseDao.allDedupeHashes().toHashSet()
            val ledgerDayKeys = expenseDao.getAllExpensesOnce()
                .filter { it.deletedAt == null }
                .mapTo(HashSet()) { manualKey(it.occurredAt, it.amountMinor, it.kind) }
            for (p in all) {
                // Never bulk-commit an amount still in a foreign currency: "Add all" has no editor and no
                // per-row confirmation, so this is the one path where a wrong figure would land in the
                // ledger with nobody having looked at it. These rows are kept queued below.
                if (p.isUnconvertedForeign) continue
                val relaxed = relaxedHashOf(p)
                val refless = p.dedupeHash == relaxed
                val dayKey = manualKey(p.occurredAt, p.amountMinor, p.kind)
                if (p.dedupeHash in committed) continue
                if (!refless && relaxed in committed) continue // its ref-less twin already committed
                if (refless && p.sourceApp != null && dayKey in ledgerDayKeys) continue // coarse twin
                // Bulk "Confirm all" (no per-item editor) → precise last4 match only; bank-name fallback is
                // editor-only (#3) so this never silently mis-attributes a same-bank non-card debit to a card.
                val pmId = paymentMethodRepository.matchConfirmedByLast4(p.last4)
                createLedgerTxn(
                    p.amountMinor, p.kind, p.occurredAt, p.merchant, p.categoryId, p.dedupeHash, TxnSource.SMS, pmId,
                    // Exact-match note only — this path writes straight to the ledger with no review.
                    note = learnedNoteFor(p.merchant),
                    fx = p.toFx(),
                )
                committed.add(p.dedupeHash)
                ledgerDayKeys.add(dayKey)
                added++
                // Deliberately NO learning here: these rows carry the app's own guesses, and recording a
                // guess as a "user choice" locks it in (learned mappings win over fresh guesses forever).
                // Deliberate choices are learned where they happen: the review editor / an editor save.
            }
            // Everything this pass handled goes — including rows skipped as duplicates, which are stale by
            // definition. The unconverted-foreign rows are the one exception: they were never committed, so
            // clearing them would silently destroy real transactions the user has not seen yet.
            all.filterNot { it.isUnconvertedForeign }.forEach { pendingDao.deleteById(it.id) }
        }
        added
    }

    suspend fun rejectPending(id: Long) = pendingDao.deleteById(id)

    suspend fun clearPending() = pendingDao.deleteAll()

    /** #5: permanently remove every SMS-captured ledger transaction. Returns how many were deleted. */
    suspend fun deleteAllCaptured(): Int = db.withTransaction {
        val count = expenseDao.countCaptured()
        expenseDao.deleteCapturedAllocations()
        expenseDao.deleteCapturedExpenses()
        count
    }

    // ---- Foreign currency (multi-currency capture) ----

    /**
     * What a capture should store for its amount, plus the receipt explaining it.
     *
     * [minor] is ALWAYS what goes in the amount column. For the ordinary same-currency alert everything
     * else is null and this is a no-op wrapper around the parsed number.
     */
    data class Fx(
        val minor: Long,
        val currency: String? = null,
        val originalMinor: Long? = null,
        val rateMicros: Long? = null,
    ) {
        /**
         * A foreign amount we could NOT convert — no key, no network, an unusable rate. The digits are
         * right but the currency is not the ledger's, so [minor] must never be treated as a final figure:
         * the review card flags it and "Add all" refuses to bulk-commit it.
         */
        val unconverted: Boolean get() = currency != null && rateMicros == null
    }

    /** The receipt a queued row carries, in the shape [createLedgerTxn] takes. */
    private fun PendingCaptureEntity.toFx(): Fx =
        Fx(minor = amountMinor, currency = fxCurrency, originalMinor = fxAmountMinor, rateMicros = fxRateMicros)

    /**
     * Resolve a parsed amount into the currency the ledger is kept in.
     *
     * Four outcomes, and the last two are the ones that matter:
     *  - no currency token, or the alert is already in the base currency → unchanged, no receipt;
     *  - converted → the base-currency figure plus the original amount and the rate that produced it;
     *  - foreign but too OLD for a live rate → the raw foreign number, flagged [Fx.unconverted];
     *  - foreign but NOT convertible → the raw foreign number, flagged [Fx.unconverted].
     *
     * [occurredAt] is the caller's RESOLVED date, not `parsed.occurredAt` — the parser returns null when a
     * message carries no readable date, and every caller has already fallen back to when it was received.
     * Passing the nullable one straight through is what broke the first build of this fix.
     *
     * The last two deliberately keep the capture instead of dropping it. This app's standing rule is
     * that a detected transaction is never silently lost, and a queued row touches no balance until the
     * user confirms it — so the safe play is to surface it, marked, rather than to discard a real payment
     * because a network call failed.
     */
    private suspend fun resolveFx(parsed: SmsParser.Parsed, amount: Long, occurredAt: Long): Fx {
        val code = parsed.currencyCode ?: return Fx(amount)
        val now = DateUtils.nowMillis()
        // A rate is only ever asked for as "right now", so it may only be applied to a message that IS
        // from right now. A live alert is seconds old and converts normally — the case this feature exists
        // for. An alert dug out of the inbox by a historical scan can be years old, and pricing a 2019
        // ringgit charge at today's rate is a knowingly wrong figure that "Add all" would then file in one
        // tap; over seven years the ringgit moved more than a tenth. Such a row is marked unconverted
        // instead, which every no-editor commit path already refuses, so the amount is set by a human.
        if (isTooOldForALiveRate(occurredAt, now)) {
            return Fx(minor = amount, currency = code, originalMinor = amount, rateMicros = null)
        }
        // A thrown exception is treated as Unavailable, not as "no currency": losing the fact that this
        // amount is foreign is the one failure that would let it be committed as base currency.
        val outcome = runCatching { currencyAi.convert(code, amount, now) }
            .getOrDefault(ConversionOutcome.Unavailable(code))
        return when (outcome) {
            // The alert names the currency the books are ALREADY kept in — an ordinary domestic capture
            // for a ringgit or dollar user. No receipt, no flag: it is not a conversion at all.
            is ConversionOutcome.NotNeeded -> Fx(amount)
            is ConversionOutcome.Converted -> outcome.conversion.let {
                Fx(
                    minor = it.baseMinor,
                    currency = it.foreignCode,
                    originalMinor = it.foreignMinor,
                    rateMicros = it.rateMicros,
                )
            }
            is ConversionOutcome.Unavailable ->
                Fx(minor = amount, currency = outcome.code, originalMinor = amount, rateMicros = null)
        }
    }

    // ---- helpers ----

    /** #6: merchant = the real merchant only (no bank-name fallback); [note] is the learned merchant
     *  note when the caller has one (quick/silent confirms), else left for the user to fill. */
    private suspend fun createLedgerTxn(
        amount: Long,
        kind: TxnKind,
        occurredAt: Long,
        merchant: String?,
        categoryId: Long,
        hash: String,
        source: TxnSource,
        paymentMethodId: Long? = null,
        note: String? = null,
        fx: Fx? = null,
    ): Long = expenseRepository.create(
        TransactionInput(
            amountMinor = amount,
            kind = kind,
            occurredAt = occurredAt,
            merchantRaw = merchant?.ifBlank { null },
            note = note?.ifBlank { null },
            allocations = listOf(AllocationInput(categoryId, amount)),
            paymentMethodId = paymentMethodId,
            source = source,
            dedupeHash = hash,
            parseConfidence = 100, // user-reviewed
            // Same split as the two editor paths: the RATE is a receipt for the stored figure, the ORIGIN
            // is a fact about the message. An unconverted foreign amount should never reach here (every
            // no-editor commit path refuses it), but storing the origin unconditionally means that if one
            // ever did, it would arrive on the row FLAGGED rather than disguised as an ordinary rupee
            // entry. The safe direction to be wrong in, on the only code path with no human in it.
            fxCurrency = fx?.currency,
            fxAmountMinor = fx?.originalMinor,
            fxRateMicros = fx?.rateMicros,
        ),
    )

    // ---- Merchant→category/note learning (#14) ----

    /** Every stored entry paired with its normalized key, for in-memory matching. Stored keys are
     *  re-normalized on the fly so entries learned before normalization existed still match. */
    private suspend fun normalizedLearned(): List<Pair<MerchantCategoryEntity, String>> =
        merchantDao.getAllOnce().mapNotNull { e -> MerchantKeys.normalize(e.merchantKey)?.let { n -> e to n } }

    /**
     * The learned entry for this raw merchant string — the NEWEST matching entry, so the user's
     * latest correction always wins over an older memory stored under another spelling.
     *
     * [allowFuzzy] widens matching beyond the exact normalized key ([MerchantKeys.sameMerchant]).
     * Pass true ONLY where the result lands in an editor the user reviews before saving; every path
     * that writes straight to the ledger sticks to exact matches — a fuzzy false positive there
     * would commit a wrong category/note with zero review.
     *
     * [preloaded] lets a bulk scan reuse one table read instead of one per SMS.
     */
    private suspend fun learnedFor(
        merchant: String?,
        allowFuzzy: Boolean,
        preloaded: List<Pair<MerchantCategoryEntity, String>>? = null,
    ): MerchantCategoryEntity? {
        val key = MerchantKeys.normalize(merchant) ?: return null
        val entries = preloaded ?: normalizedLearned()
        return entries
            .filter { (_, n) -> n == key || (allowFuzzy && MerchantKeys.sameMerchant(key, n)) }
            .maxByOrNull { (e, _) -> e.updatedAt }
            ?.first
    }

    /** The note the user last gave this merchant, or null. Fuzzy only for editor pre-fills. */
    suspend fun learnedNoteFor(merchant: String?, allowFuzzy: Boolean = false): String? =
        learnedFor(merchant, allowFuzzy)?.takeIf { it.noteOff != true }?.note?.takeIf { it.isNotBlank() }

    /** The editor's "Remember note" tick for this merchant: false only once the user has unticked it
     *  (Amazon, Blinkit — a different thing every order). Unknown merchants default to ticked. */
    suspend fun noteRememberedFor(merchant: String?): Boolean {
        // Same order the save uses (learnMerchantCategory): this exact shop's own entry first, only then
        // the newest similar spelling — so "Amazon Prime" never shows (or inherits) "Amazon"'s untick.
        val key = MerchantKeys.normalize(merchant) ?: return true
        val entries = normalizedLearned()
        val own = entries.filter { (_, n) -> n == key }.maxByOrNull { (e, _) -> e.updatedAt }?.first
        return (own ?: learnedFor(merchant, allowFuzzy = true, preloaded = entries))?.noteOff != true
    }

    /**
     * G1 (docs/AI-RESEARCH.md): true when this merchant already has a learned category mapping. The AI
     * categorizer is consulted ONLY when this is false — a learned pick always wins outright and AI never
     * competes with it. Uses fuzzy matching (the same widening the review surfaces use) so a merchant the
     * user taught under a sibling spelling still counts as "learned" and is left alone.
     */
    suspend fun hasLearnedCategory(merchant: String?): Boolean =
        learnedFor(merchant, allowFuzzy = true) != null

    /**
     * A one-read snapshot predicate for G1 batch checks: reads the learned table ONCE and returns
     * `merchant -> is-learned` (fuzzy, same widening as the review surfaces). Lets a caller test many rows
     * without one full-table read per row (the AI review collector uses this over a scan's worth of rows).
     */
    suspend fun learnedMerchantPredicate(): (String?) -> Boolean {
        val entries = normalizedLearned()
        return predicate@{ merchant ->
            val key = MerchantKeys.normalize(merchant) ?: return@predicate false
            entries.any { (_, n) -> n == key || MerchantKeys.sameMerchant(key, n) }
        }
    }

    /**
     * The user's learned merchant→category shortcuts as (merchant, category-name) pairs, newest first, capped
     * to [limit] — sent to the AI categorizer as reference so it can recognise a spelling variant of a merchant
     * the user already tagged and REPRODUCE that category (enhancing the learned memory, never overriding it).
     * Only mappings whose category still exists and isn't archived are included; names only (no amounts/dates).
     */
    suspend fun learnedCategoryPairs(limit: Int = 100): List<Pair<String, String>> {
        val cats = categoryDao.getAllOnce().associateBy { it.id }
        return merchantDao.getAllOnce()
            .sortedByDescending { it.updatedAt }
            .mapNotNull { e ->
                val cat = cats[e.categoryId]?.takeIf { !it.isArchived } ?: return@mapNotNull null
                e.merchantKey to cat.name
            }
            .take(limit)
    }

    /**
     * Remember this merchant's category/note so future captures pre-fill them.
     *
     * Category: [categoryId] is stored as-is when [categoryDeliberate] (the user picked it). A
     * note-only teach (categoryDeliberate = false) keeps the newest ALREADY-learned category for
     * this merchant instead — re-arming an old row's guessed category must not bury a newer
     * correction stored under a sibling spelling. Written only under the current key, never onto
     * fuzzy siblings, so one false-positive match can never rewrite a whole cluster.
     *
     * Notes: when [replaceNote] (the user edited the note field) the given [note] is stored —
     * including a deliberate clear — and the change is propagated onto sibling spellings that
     * carried the PREVIOUS note (or none), so the old note can't resurrect; a sibling's own
     * different note (a fuzzy-clustered but genuinely different business) is never touched.
     * Otherwise the key's own note is preserved, inheriting the cluster's newest note only when
     * this key never had an entry of its own.
     */
    private suspend fun learnMerchantCategory(
        merchant: String?,
        categoryId: Long,
        note: String? = null,
        replaceNote: Boolean = false,
        categoryDeliberate: Boolean = true,
        rememberNote: Boolean? = null,
    ) {
        val key = MerchantKeys.normalize(merchant) ?: return
        val cluster = normalizedLearned().filter { (_, n) -> n == key || MerchantKeys.sameMerchant(key, n) }
        val exactEntry = cluster.filter { (_, n) -> n == key }.maxByOrNull { (e, _) -> e.updatedAt }?.first
        val newestEntry = cluster.maxByOrNull { (e, _) -> e.updatedAt }?.first
        val finalCategory = if (categoryDeliberate) categoryId else newestEntry?.categoryId ?: categoryId
        // "Remember note" tick: the user's explicit choice wins; otherwise keep what this merchant had
        // (its own entry first, else the cluster's newest — same inheritance as the note itself).
        val noteOff: Boolean? = when (rememberNote) {
            true -> null
            false -> true
            null -> (exactEntry ?: newestEntry)?.noteOff?.takeIf { it }
        }
        val newNote = note?.trim()?.takeIf { it.isNotBlank() }
        val keptNote = when {
            noteOff == true -> null // unticked: never store this merchant's note
            replaceNote -> newNote
            newNote != null -> newNote
            exactEntry != null -> exactEntry.note // the key's own note (even a cleared one) wins
            else -> newestEntry?.note
        }
        merchantDao.upsert(
            MerchantCategoryEntity(
                merchantKey = key,
                categoryId = finalCategory,
                updatedAt = DateUtils.nowMillis(),
                note = keptNote,
                noteOff = noteOff,
            ),
        )
        if (replaceNote || rememberNote == false) {
            // Only the NOTE spreads to sibling spellings (so the old note can't resurrect under one). The
            // untick itself stays on this shop: a similar-looking name ("Amazon Fresh") keeps its own choice.
            val previousNote = exactEntry?.note
            val siblings = cluster.map { (e, _) -> e }.filter {
                it.merchantKey != key && it.noteOff != true && it.note != keptNote &&
                    (it.note == previousNote || it.note == null)
            }
            if (siblings.isNotEmpty()) merchantDao.insertAll(siblings.map { it.copy(note = keptNote) })
        }
    }

    /**
     * Learn from the user correcting a captured transaction after the fact — a timeline recategorise,
     * or an editor save on an SMS/NOTIFICATION row (pass its [note] with [noteShown] = true so the
     * merchant note updates too; pass [categoryDeliberate] = false for a note-only save so the row's
     * unchanged — possibly guessed — category isn't re-learned). No-op for non-capture rows or rows
     * without a merchant.
     */
    suspend fun learnFromTransaction(
        expenseId: Long,
        categoryId: Long,
        note: String? = null,
        noteShown: Boolean = false,
        categoryDeliberate: Boolean = true,
        rememberNote: Boolean? = null,
    ) {
        val expense = expenseDao.getByIdWithAllocations(expenseId)?.expense ?: return
        if (expense.source == TxnSource.SMS || expense.source == TxnSource.NOTIFICATION) {
            learnMerchantCategory(
                expense.merchantRaw, categoryId, note,
                replaceNote = noteShown, categoryDeliberate = categoryDeliberate, rememberNote = rememberNote,
            )
        }
    }

    /** Drop learned mappings whose category was since deleted (so a stale id is never reused). */
    suspend fun pruneLearnedOrphans() = runCatching { merchantDao.pruneOrphans() }

    private fun hashFor(parsed: SmsParser.Parsed, occurredAt: Long, amount: Long, kind: TxnKind): String =
        dedupeHash(occurredAt, amount, kind, parsed.last4, parsed.merchant, parsed.refNumber)

    /** The canonical dedupe hash. Input format is FROZEN — every stored hash was built from it. */
    private fun dedupeHash(occurredAt: Long, amount: Long, kind: TxnKind, last4: String?, merchant: String?, ref: String?): String {
        // Fixed-zone day bucket so existing hashes stay valid and a re-scan after travel can't slip past dedupe.
        val day = DateUtils.dedupeEpochDay(occurredAt)
        val key = last4 ?: merchant?.lowercase() ?: ""
        return sha256("sms|$day|$amount|${kind.name}|$key|${ref ?: ""}")
    }

    /**
     * The hash this capture WOULD have if its reference number were missing — the twin-collapse pivot
     * (Phase 4). Two facts make it powerful: (a) a ref-less capture's stored hash IS its relaxed hash,
     * so "row/draft is ref-less" = `dedupeHash == relaxedHash`, and (b) a with-ref capture's ref-less
     * twin stores EXACTLY this value, so `relaxedHash in ledger/queue hashes` finds the twin with zero
     * false positives (a genuinely distinct with-ref transaction stores a different hash).
     */
    private fun relaxedHashFor(occurredAt: Long, amount: Long, kind: TxnKind, last4: String?, merchant: String?): String =
        dedupeHash(occurredAt, amount, kind, last4, merchant, ref = null)

    private fun relaxedHashOf(parsed: SmsParser.Parsed, occurredAt: Long, amount: Long, kind: TxnKind): String =
        relaxedHashFor(occurredAt, amount, kind, parsed.last4, parsed.merchant)

    private fun relaxedHashOf(p: PendingCaptureEntity): String =
        relaxedHashFor(p.occurredAt, p.amountMinor, p.kind, p.last4, p.merchant)

    /** Day+amount+kind key used to skip captures that would duplicate the user's own entries (fixed-zone day). */
    private fun manualKey(occurredAt: Long, amount: Long, kind: TxnKind): String {
        val day = DateUtils.dedupeEpochDay(occurredAt)
        return "$day|$amount|${kind.name}"
    }

    /** @return the resolved category id (learned merchant mapping first, then best guess; falls back to "Other"). */
    private suspend fun resolveCategory(
        parsed: SmsParser.Parsed,
        kind: TxnKind,
        allowFuzzy: Boolean,
        preloaded: List<Pair<MerchantCategoryEntity, String>>? = null,
    ): Long {
        // #14: if the user has categorised this merchant before, reuse that choice. The learned id is
        // verified live + unarchived (a mapping can outlive its category, e.g. post-restore/archive) —
        // an unverifiable id falls through to the normal guess instead of breaking the insert.
        learnedFor(parsed.merchant, allowFuzzy, preloaded)?.let { learned ->
            val cat = categoryDao.getById(learned.categoryId)
            if (cat != null && !cat.isArchived) return learned.categoryId
        }
        parsed.categoryHint?.let { hint -> categoryId(hint)?.let { return it } }
        return when (kind) {
            TxnKind.INCOME -> categoryId("Other Income") ?: fallbackCategory()
            TxnKind.EXPENSE -> guessExpenseCategory(parsed.merchant)?.let { categoryId(it) } ?: fallbackCategory()
        }
    }

    private suspend fun categoryId(name: String): Long? = categoryDao.getByName(name)?.id

    private suspend fun fallbackCategory(): Long =
        categoryDao.getByName("Other")?.id ?: categoryDao.getAllOnce().firstOrNull()?.id ?: 1L

    /** Map a merchant to a seed expense category via the icon keyword rules; null if unknown. */
    private fun guessExpenseCategory(merchant: String?): String? {
        if (merchant.isNullOrBlank()) return null
        return iconKeyToCategory[IconAssigner.keyFor(merchant)]
    }

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString { bytes.forEach { append("%02x".format(it)) } }
    }

    companion object {
        const val REVIEW_THRESHOLD = 70

        /**
         * The plain-English result of a scan. Pure, so it is directly testable.
         *
         * **It must always report how many messages were READ.** The old wording said "Nothing new to
         * review in that range" whenever nothing was queued — identically for a scan that read zero
         * messages and one that read two hundred and recognised every one as already held. Those are
         * opposite facts: the first means Spends cannot see the inbox at all, the second means it can
         * see it perfectly. During the July 2026 capture investigation that single sentence sent the
         * diagnosis down a dead end, because the owner's manual entries were legitimately masking every
         * message and the screen gave no way to tell.
         *
         * [ScanResult.scanned] counts every row read from the inbox, so `scanned == 0` is the honest
         * "there is nothing here to read" signal, and it now gets said out loud.
         */
        fun scanMessage(r: ScanResult?): String = when {
            r == null -> "Couldn't read the inbox."
            // Must come first: demo mode refuses to read at all, and its zero counts are not a statement
            // about the owner's real inbox. Reporting it as "no messages" would be a confident lie about
            // the exact thing this function exists to report honestly.
            r.refusedDemoMode -> "Not while demo mode is on — your real messages are left alone."
            r.scanned == 0 -> "No messages at all in that range — Spends couldn't see a single one."
            r.queued == 0 -> "Read ${r.scanned} message${plural(r.scanned)}, nothing new to review" +
                if (r.skippedDuplicate > 0) " · skipped ${r.skippedDuplicate} you already have" else ""
            else -> "Queued ${r.queued} to review · read ${r.scanned}" +
                if (r.skippedDuplicate > 0) " · skipped ${r.skippedDuplicate} already-known" else ""
        }

        private fun plural(n: Int) = if (n == 1) "" else "s"

        /**
         * The plain-English result of a card scan. Pure, so it is directly testable — the message it
         * replaced had none, and was the site of a defect three review rounds in a row.
         *
         * [threw] and a null [added] are DIFFERENT causes and must not share a sentence. The first
         * version of this said "not while demo mode is on" for both, so a `SecurityException` from a
         * revoked READ_SMS — the exact permission split MIUI and ColorOS expose separately — told the
         * owner to turn off a mode that wasn't on, and sent them looking in the wrong place entirely.
         */
        fun cardScanMessage(scan: CardScan?, threw: Boolean): String = when {
            threw -> "Couldn't read your messages — check Spends still has SMS permission."
            scan == null -> "Couldn't read the inbox."
            scan.refusedDemoMode -> "Not while demo mode is on — your real messages were left unread."
            scan.added > 0 -> "Found ${scan.added} new card${plural(scan.added)} or bank${plural(scan.added)} to review"
            else -> "No new cards or banks found in SMS"
        }

        /** #7: after this many ignores of the SAME shop, stop notifying (queue silently instead). Was 3 until
         *  24 Dec 2026; the owner found that Ignore did nothing he could see.
         *  Public because the "Silenced alerts" screen has to say how close a pattern is to going quiet —
         *  a threshold only this file knows is one the owner can only discover by tripping over it. */
        const val IGNORE_SUPPRESS_THRESHOLD = 2

        /** An alert that names no shop stands for the whole bank, so it takes one more. */
        const val IGNORE_SUPPRESS_THRESHOLD_NO_SHOP = 3

        /**
         * How old an alert may be and still be priced at today's exchange rate.
         *
         * The AI is only ever asked "how many rupees is 1 ringgit RIGHT NOW", so the answer is only honest
         * about a message from around now. Two days is generous for the case this feature is for — a card
         * alert arriving while abroad, converted within seconds — while keeping a historical inbox scan
         * from silently repricing years of old travel at this week's rate. Anything older is queued flagged
         * and unconverted, which every no-editor commit path refuses.
         */
        const val STALE_FOR_LIVE_RATE_MILLIS = 2 * 24 * 60 * 60 * 1000L

        /**
         * Whether an alert is too old to be priced at today's exchange rate.
         *
         * Pure and internal so the rule can be tested on its own — it decides whether a figure is
         * converted or held back for a human, which is not something to leave only reachable through a
         * database, a cursor and a network call.
         *
         * A message dated slightly in the FUTURE is treated as current, not stale: phone clocks drift and
         * an SMS timestamped a minute ahead is plainly a live alert, not history.
         */
        internal fun isTooOldForALiveRate(occurredAt: Long, nowMillis: Long): Boolean =
            nowMillis - occurredAt > STALE_FOR_LIVE_RATE_MILLIS

        private val iconKeyToCategory = mapOf(
            "food" to "Food", "fastfood" to "Food", "coffee" to "Food",
            "grocery" to "Groceries", "shopping" to "Shopping", "clothing" to "Shopping",
            "entertainment" to "Entertainment", "music" to "Entertainment",
            "health" to "Health", "fitness" to "Fitness", "travel" to "Travel",
            "fuel" to "Fuel", "utilities" to "Utilities", "bills" to "Bills", "rent" to "Rent",
            "subscriptions" to "Subscriptions", "personal_care" to "Personal Care",
            "education" to "Education", "investments" to "Investments", "loan_emi" to "Loan/EMI",
            "gifts" to "Gifts", "transport" to "Transport", "car" to "Transport",
        )
    }
}
