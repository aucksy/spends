package com.spends.app.data.backup

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.withTransaction
import com.spends.app.core.time.DateUtils
import com.spends.app.data.db.SpendsDatabase
import com.spends.app.data.demo.DemoMode
import com.spends.app.data.db.entity.AllocationEntity
import com.spends.app.data.db.entity.CategoryEntity
import com.spends.app.data.db.entity.ExpenseEntity
import com.spends.app.data.db.entity.MerchantCategoryEntity
import com.spends.app.data.db.entity.PaymentMethodEntity
import com.spends.app.data.db.entity.RecurringRuleEntity
import com.spends.app.data.settings.SettingsRepository
import com.spends.app.core.money.AppCurrency
import com.spends.app.data.settings.SettingsState
import com.spends.app.domain.model.CategoryUsage
import com.spends.app.domain.model.DefaultLanding
import com.spends.app.domain.model.Direction
import com.spends.app.domain.model.PaymentMethodType
import com.spends.app.domain.model.RecurrenceFreq
import com.spends.app.domain.model.ThemeMode
import com.spends.app.domain.model.TxnKind
import com.spends.app.domain.model.TxnSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

private val Context.backupMetaStore: DataStore<Preferences> by preferencesDataStore(name = "backup_meta")
private val LAST_BACKUP_AT = longPreferencesKey("last_backup_at")
private val LAST_AUTO_ATTEMPT_AT = longPreferencesKey("last_auto_attempt_at")

/** Raised when a backup can't be made yet because no recovery password has been set (encryption gate). */
class BackupNotProtectedException : Exception("Set a backup password first so your backups are encrypted.")

/** Raised when restoring a backup whose key isn't on this device (e.g. a new phone) — prompt for the password. */
class BackupNeedsPasswordException : Exception("Enter your backup password to restore this backup.")

/**
 * Builds/restores the full-state snapshot (PRD §4.12) and orchestrates it against the user's Drive
 * appDataFolder. A token from [DriveAuthManager] is passed in by the UI for each network op so the
 * short-lived OAuth token is always fresh.
 */
@Singleton
class BackupRepository @Inject constructor(
    private val db: SpendsDatabase,
    private val settingsRepository: SettingsRepository,
    private val driveClient: DriveClient,
    private val secureKeyStore: SecureKeyStore,
    @ApplicationContext private val context: Context,
) {
    private val categoryDao = db.categoryDao()
    private val expenseDao = db.expenseDao()
    private val recurringDao = db.recurringDao()
    private val paymentMethodDao = db.paymentMethodDao()
    private val merchantCategoryDao = db.merchantCategoryDao()

    // Serialises Drive operations so the daily worker and a user-tapped "Back up now" can't race
    // (e.g. both create the "Spends Backup" folder at once).
    private val driveMutex = Mutex()

    val lastBackupAt: Flow<Long?> = context.backupMetaStore.data.map { it[LAST_BACKUP_AT] }

    // ---- Snapshot build / apply (local) ----

    /**
     * Backup and restore are both disabled while demo mode is on, and this is where that is enforced.
     *
     * [buildSnapshot] and [applySnapshot] are the only two chokepoints — every public path (Drive backup,
     * Drive restore, local `.spsenc` export, local import, the daily worker) funnels through one of them, so
     * guarding the pair covers all of them without six separate checks that a later edit could forget.
     *
     * Why it matters in both directions:
     *  - **Backing up** in demo mode would upload fabricated data to the user's real Drive folder, where it
     *    would sit in the restore picker looking exactly like a genuine snapshot.
     *  - **Restoring** in demo mode would unpack real financial data into the demo sandbox, which the next
     *    "Reset demo data" then destroys.
     *
     * The Backup & Restore settings section is hidden in demo mode too; this is the guarantee behind it.
     */
    private fun requireNotDemo(action: String) {
        check(!DemoMode.isEnabled(context)) { "$action is not available in demo mode" }
    }

    suspend fun buildSnapshot(): Snapshot {
        requireNotDemo("Backup")
        val settings = settingsRepository.settings.first()
        return Snapshot(
            schemaVersion = Snapshot.CURRENT_SCHEMA,
            createdAt = DateUtils.nowMillis(),
            data = SnapshotData(
                settings = settings.toSnapshot(),
                categories = categoryDao.getAllOnce().map { it.toSnapshot() },
                expenses = expenseDao.getAllExpensesOnce().map { it.toSnapshot() },
                allocations = expenseDao.getAllAllocationsOnce().map { it.toSnapshot() },
                recurring = recurringDao.getAllOnce().map { it.toSnapshot() },
                paymentMethods = paymentMethodDao.getAllOnce().map { it.toSnapshot() },
                merchantCategories = merchantCategoryDao.getAllOnce().map { it.toSnapshot() },
            ),
        )
    }

    suspend fun applySnapshot(snapshot: Snapshot) {
        requireNotDemo("Restore")
        // The "transfer" kind was removed from the app. An OLD backup can still hold kind="TRANSFER"
        // rows; blindly restoring them would coerce each to an EXPENSE (see the toEntity fallback) and
        // WRONGLY subtract it from the balance. Transfers were always balance-neutral, so we DROP them on
        // restore instead — the expenses, their allocations, and any transfer recurring rule.
        val transferExpenseIds = snapshot.data.expenses.filter { !isKnownKind(it.kind) }.map { it.id }.toHashSet()
        val expenses = snapshot.data.expenses.filter { it.id !in transferExpenseIds }
        val allocations = snapshot.data.allocations.filter { it.expenseId !in transferExpenseIds }
        val recurring = snapshot.data.recurring.filter { isKnownKind(it.kind) }
        db.withTransaction {
            expenseDao.deleteAllAllocations()
            expenseDao.deleteAllExpenses()
            recurringDao.deleteAll()
            categoryDao.deleteAll()
            categoryDao.insertAll(snapshot.data.categories.map { it.toEntity() })
            expenseDao.insertExpenses(expenses.map { it.toEntity() })
            expenseDao.insertAllocations(allocations.map { it.toEntity() })
            recurringDao.insertAll(recurring.map { it.toEntity() })
            paymentMethodDao.deleteAll()
            paymentMethodDao.insertAll(snapshot.data.paymentMethods.map { it.toEntity() })
            if (snapshot.schemaVersion >= 5) {
                // v5+ backups own the learned merchant memory: full replace, filtered so a mapping
                // whose category isn't in this snapshot is never restored.
                merchantCategoryDao.deleteAll()
                val restoredCategoryIds = snapshot.data.categories.mapTo(HashSet()) { it.id }
                merchantCategoryDao.insertAll(
                    snapshot.data.merchantCategories
                        .filter { it.categoryId in restoredCategoryIds }
                        .map { it.toEntity() },
                )
            } else {
                // A pre-v5 backup carries no learned memory — KEEP the device's learning (the old
                // behavior; wiping it here would punish restoring a day-old backup) and drop only
                // entries whose category no longer exists after the category swap above.
                merchantCategoryDao.pruneOrphans()
            }
        }
        settingsRepository.restore(snapshot.data.settings.toState())
    }

    /** A transaction kind the current app still understands (income / expense). Everything else — a
     *  legacy "TRANSFER" from an old backup — is dropped on restore rather than mis-mapped to expense. */
    private fun isKnownKind(kind: String): Boolean =
        TxnKind.entries.any { it.name == kind }

    // ---- Encryption policy ----

    /** True when this device can make/read encrypted backups without a password (DEK armed). */
    fun isBackupProtected(): Boolean = secureKeyStore.isReady()

    /** True once a recovery password has been set. */
    fun hasBackupPassword(): Boolean = secureKeyStore.hasPassword()

    /** Set/replace the recovery password (PBKDF2 runs off the main thread). Keeps the same device DEK. */
    suspend fun setBackupPassword(password: CharArray) = withContext(Dispatchers.Default) {
        secureKeyStore.setPassword(password)
    }

    /** Remove the recovery password so future backups are written unencrypted (#8). */
    fun clearBackupPassword() = secureKeyStore.clearPassword()

    /**
     * Bytes of a snapshot for storage. When a recovery password is set the backup is encrypted (any device
     * can recover it with the password); otherwise it's plaintext gzip-JSON so it restores on ANY device
     * with no password — passwords are now optional and a forgotten one can never lock the user out (#8).
     * Either way real bytes are always produced, so a backup can never silently no-op (the #7 trap).
     */
    private fun backupBytesFor(snapshot: Snapshot): ByteArray {
        val bundle = secureKeyStore.wrapBundle()
            ?: return BackupCodec.encode(snapshot)
        return BackupCrypto.seal(BackupCodec.encode(snapshot), secureKeyStore.dek(), bundle)
    }

    /** Decode a backup, transparently decrypting new (encrypted) files and still accepting legacy plaintext. */
    private fun decodeAny(bytes: ByteArray): Snapshot {
        if (!BackupCrypto.isEncrypted(bytes)) return BackupCodec.decode(bytes) // legacy plaintext gzip
        if (!secureKeyStore.isReady()) throw BackupNeedsPasswordException()
        val plain = try {
            BackupCrypto.openWithDek(bytes, secureKeyStore.dek())
        } catch (e: Exception) {
            // Encrypted with another device's DEK (e.g. a backup from a different phone) — need the password.
            throw BackupNeedsPasswordException()
        }
        return BackupCodec.decode(plain)
    }

    /** Decode an encrypted backup with the recovery password, re-arming this device for zero-hassle after. */
    private fun decodeWithPassword(bytes: ByteArray, password: CharArray): Snapshot {
        val recovered = BackupCrypto.openWithPassword(bytes, password) // throws WrongBackupPasswordException
        secureKeyStore.importRecovered(recovered.dek, recovered.bundle)
        return BackupCodec.decode(recovered.plaintext)
    }

    // ---- Local file backup (no network) ----

    /** Encrypted bytes of the current full snapshot — for writing to a user-picked local file. */
    suspend fun buildBackupBytes(): ByteArray = backupBytesFor(buildSnapshot())

    /** Decode + apply a backup read from a local file (replaces all current data). */
    suspend fun restoreFromBytes(bytes: ByteArray) = applySnapshot(decodeAny(bytes))

    /** Decode + apply a local-file backup using the recovery password (new-device path). */
    suspend fun restoreFromBytesWithPassword(bytes: ByteArray, password: CharArray) =
        applySnapshot(decodeWithPassword(bytes, password))

    // ---- Drive operations (token supplied by the caller) ----

    /** Upload a fresh (encrypted) snapshot to the "Spends Backup" folder, validate, prune by [BackupRetention]. */
    suspend fun backupNow(token: String, onUploaded: () -> Unit = {}): Long = driveMutex.withLock {
        val folderId = driveClient.ensureBackupFolder(token)
        val snapshot = buildSnapshot()
        val bytes = backupBytesFor(snapshot)
        val name = BackupCodec.FILE_NAME_PREFIX + stamp(snapshot.createdAt) + BackupCodec.ENCRYPTED_EXTENSION
        val fileId = driveClient.create(token, name, bytes, folderId)
        onUploaded()
        // Validate: re-download + decode (cheap guard against truncation).
        decodeAny(driveClient.download(token, fileId))
        runCatching { prune(token, folderId) }
        setLastBackupAt(snapshot.createdAt)
        snapshot.createdAt
    }

    suspend fun listBackups(token: String): List<DriveFile> = driveMutex.withLock {
        val folderId = driveClient.ensureBackupFolder(token)
        driveClient.list(token, folderId).filter { it.name.startsWith(BackupCodec.FILE_NAME_PREFIX) }
    }

    /** Download + decode a chosen backup, take a pre-restore safety copy, then apply it. */
    suspend fun restoreFrom(token: String, fileId: String) = driveMutex.withLock {
        val snapshot = decodeAny(driveClient.download(token, fileId))
        backupSafetyCopy(token)
        applySnapshot(snapshot)
        BackupNudge.markDriveRestored(context)
    }

    /** New-device Drive restore: decrypt with the recovery password, safety-copy, then apply. */
    suspend fun restoreFromWithPassword(token: String, fileId: String, password: CharArray) = driveMutex.withLock {
        val snapshot = decodeWithPassword(driveClient.download(token, fileId), password)
        backupSafetyCopy(token) // armed now — the password just imported the DEK
        applySnapshot(snapshot)
        BackupNudge.markDriveRestored(context)
    }

    /** Best-effort pre-restore safety copy (skipped silently if not protected yet, e.g. a fresh device). */
    private suspend fun backupSafetyCopy(token: String) {
        runCatching {
            val folderId = driveClient.ensureBackupFolder(token)
            val safety = buildSnapshot()
            val safetyName = BackupCodec.SAFETY_NAME_PREFIX + stamp(safety.createdAt) + BackupCodec.ENCRYPTED_EXTENSION
            driveClient.create(token, safetyName, backupBytesFor(safety), folderId)
        }
    }

    private suspend fun prune(token: String, folderId: String) {
        // Real backups follow [BackupRetention]: the newest 60 plus the newest of each of 90 days, so a burst
        // of uploads can never evict older days. Safety copies keep their own small budget, so a burst of
        // restores can't evict real backups either.
        val files = driveClient.list(token, folderId)
        val doomed = BackupRetention.toDelete(files.map { it.name }).toHashSet()
        files.filter { it.name in doomed }
            .forEach { runCatching { driveClient.delete(token, it.id) } }
        files.filter { it.name.startsWith(BackupCodec.SAFETY_NAME_PREFIX) }
            .drop(10)
            .forEach { runCatching { driveClient.delete(token, it.id) } }
    }

    /**
     * Automatic backups only: false when one was ATTEMPTED within [BackupRetention.MIN_AUTO_GAP_MILLIS].
     * Stamped before the upload starts, so a run the phone kills half-way still counts — that re-run loop is
     * one way a burst of uploads happens.
     */
    suspend fun claimAutoBackupSlot(now: Long = DateUtils.nowMillis()): Boolean {
        val last = context.backupMetaStore.data.first()[LAST_AUTO_ATTEMPT_AT] ?: 0L
        if (!BackupRetention.mayRunAuto(last, now)) return false
        context.backupMetaStore.edit { it[LAST_AUTO_ATTEMPT_AT] = now }
        return true
    }

    /** Undo [claimAutoBackupSlot] after an upload that failed with an error, so WorkManager's retry can run. */
    suspend fun releaseAutoBackupSlot() {
        context.backupMetaStore.edit { it.remove(LAST_AUTO_ATTEMPT_AT) }
    }

    private suspend fun setLastBackupAt(millis: Long) {
        context.backupMetaStore.edit { it[LAST_BACKUP_AT] = millis }
    }

    private fun stamp(millis: Long): String =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(millis))
}

// ---- Entity <-> Snapshot mappers ----

private fun CategoryEntity.toSnapshot() = SnapshotCategory(
    id, name, iconKey, colorHex, isCustom, isArchived, excludeFromSpend, sortOrder, usage.name,
    iconCustomized = iconCustomized,
)

private fun SnapshotCategory.toEntity() = CategoryEntity(
    id = id, name = name, iconKey = iconKey, colorHex = colorHex, isCustom = isCustom,
    isArchived = isArchived, excludeFromSpend = excludeFromSpend, sortOrder = sortOrder,
    usage = runCatching { CategoryUsage.valueOf(usage) }.getOrDefault(CategoryUsage.EXPENSE),
    iconCustomized = iconCustomized,
)

private fun ExpenseEntity.toSnapshot() = SnapshotExpense(
    id, amountMinor, occurredAt, merchantRaw, note, paymentMethodId, source.name, kind.name,
    direction.name, parseConfidence, dedupeHash, rawCaptureId, createdAt, updatedAt, deletedAt,
    recurringRuleId, fxCurrency, fxAmountMinor, fxRateMicros,
)

private fun SnapshotExpense.toEntity() = ExpenseEntity(
    id = id, amountMinor = amountMinor, occurredAt = occurredAt, merchantRaw = merchantRaw, note = note,
    paymentMethodId = paymentMethodId,
    source = runCatching { TxnSource.valueOf(source) }.getOrDefault(TxnSource.IMPORT),
    kind = runCatching { TxnKind.valueOf(kind) }.getOrDefault(TxnKind.EXPENSE),
    direction = runCatching { Direction.valueOf(direction) }.getOrDefault(Direction.DEBIT),
    parseConfidence = parseConfidence, dedupeHash = dedupeHash, rawCaptureId = rawCaptureId,
    createdAt = createdAt, updatedAt = updatedAt, deletedAt = deletedAt, recurringRuleId = recurringRuleId,
    fxCurrency = fxCurrency, fxAmountMinor = fxAmountMinor, fxRateMicros = fxRateMicros,
)

private fun AllocationEntity.toSnapshot() = SnapshotAllocation(id, expenseId, categoryId, amountMinor)

private fun SnapshotAllocation.toEntity() = AllocationEntity(id, expenseId, categoryId, amountMinor)

private fun RecurringRuleEntity.toSnapshot() = SnapshotRecurring(
    id = id, amountMinor = amountMinor, kind = kind.name, categoryId = categoryId, merchant = merchant,
    note = note, frequency = frequency.name, intervalCount = intervalCount, anchorDay = anchorDay,
    startDate = startDate, nextRunAt = nextRunAt, lastRunAt = lastRunAt, active = active,
    createdAt = createdAt, updatedAt = updatedAt, occurrenceLimit = occurrenceLimit,
    paymentMethodId = paymentMethodId,
)

private fun SnapshotRecurring.toEntity() = RecurringRuleEntity(
    id = id, amountMinor = amountMinor,
    kind = runCatching { TxnKind.valueOf(kind) }.getOrDefault(TxnKind.EXPENSE),
    categoryId = categoryId, merchant = merchant, note = note,
    frequency = runCatching { RecurrenceFreq.valueOf(frequency) }.getOrDefault(RecurrenceFreq.MONTHLY),
    intervalCount = intervalCount, anchorDay = anchorDay, startDate = startDate, nextRunAt = nextRunAt,
    lastRunAt = lastRunAt, active = active, createdAt = createdAt, updatedAt = updatedAt,
    occurrenceLimit = occurrenceLimit, paymentMethodId = paymentMethodId,
)

private fun MerchantCategoryEntity.toSnapshot() = SnapshotMerchantCategory(
    merchantKey = merchantKey, categoryId = categoryId, updatedAt = updatedAt, note = note, noteOff = noteOff,
)

private fun SnapshotMerchantCategory.toEntity() = MerchantCategoryEntity(
    merchantKey = merchantKey, categoryId = categoryId, updatedAt = updatedAt, note = note, noteOff = noteOff,
)

private fun PaymentMethodEntity.toSnapshot() = SnapshotPaymentMethod(
    id = id, type = type.name, label = label, institution = institution, last4 = last4,
    colorHex = colorHex, billingDay = billingDay, dueDay = dueDay, reviewed = reviewed,
    dismissed = dismissed, firstSeenAt = firstSeenAt, lastActivityAt = lastActivityAt,
    proposedBillingDay = proposedBillingDay,
)

private fun SnapshotPaymentMethod.toEntity() = PaymentMethodEntity(
    id = id,
    type = runCatching { PaymentMethodType.valueOf(type) }.getOrDefault(PaymentMethodType.CREDIT_CARD),
    label = label, institution = institution, last4 = last4, colorHex = colorHex,
    billingDay = billingDay, dueDay = dueDay, reviewed = reviewed, dismissed = dismissed,
    firstSeenAt = firstSeenAt, lastActivityAt = lastActivityAt, proposedBillingDay = proposedBillingDay,
)

private fun SettingsState.toSnapshot() = SnapshotSettings(
    onboardingComplete, themeMode.name, dynamicColor, salaryCycleStartDay, defaultLanding.name,
    carryForwardEnabled, trashRetentionDays, autoBackupEnabled,
    carryForwardAnchorEpochDay, carryForwardOpeningMinor, hideCapturedInLists,
    autoDarkStartMinute, autoDarkEndMinute, autoBackupMinuteOfDay, smartCycleEnabled,
    smartCycleResetDay, baseCurrency.code, followSalaryDate,
)

private fun SnapshotSettings.toState() = SettingsState(
    onboardingComplete = onboardingComplete,
    themeMode = runCatching { ThemeMode.valueOf(themeMode) }.getOrDefault(ThemeMode.SYSTEM),
    dynamicColor = dynamicColor,
    salaryCycleStartDay = salaryCycleStartDay,
    defaultLanding = runCatching { DefaultLanding.valueOf(defaultLanding) }.getOrDefault(DefaultLanding.TRANSACTIONS),
    carryForwardEnabled = carryForwardEnabled,
    trashRetentionDays = trashRetentionDays,
    autoBackupEnabled = autoBackupEnabled,
    carryForwardAnchorEpochDay = carryForwardAnchorEpochDay,
    carryForwardOpeningMinor = carryForwardOpeningMinor,
    hideCapturedInLists = hideCapturedInLists,
    autoDarkStartMinute = autoDarkStartMinute,
    autoDarkEndMinute = autoDarkEndMinute,
    autoBackupMinuteOfDay = autoBackupMinuteOfDay,
    smartCycleEnabled = smartCycleEnabled,
    smartCycleResetDay = smartCycleResetDay,
    // An unknown/absent code falls back to INR — the currency every pre-v6 backup was written in.
    baseCurrency = AppCurrency.fromCodeOrDefault(baseCurrency),
    followSalaryDate = followSalaryDate,
)
