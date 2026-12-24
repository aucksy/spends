package com.spends.app.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.spends.app.core.money.AppCurrency
import com.spends.app.core.time.SalaryDates
import com.spends.app.data.ai.AiProvider
import com.spends.app.domain.model.DefaultLanding
import com.spends.app.domain.model.SmsCaptureMode
import com.spends.app.domain.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Immutable snapshot of all user preferences. */
data class SettingsState(
    val onboardingComplete: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    // Dormant since v0.12.0 (Material You removed — we always use the design-system green). Kept so old
    // backups still deserialize; the theme no longer reads it.
    val dynamicColor: Boolean = false,
    // Auto theme window in minutes-of-day: dark from [autoDarkStartMinute, autoDarkEndMinute). Default
    // 20:00 → 06:00 (wraps past midnight). Only used when themeMode == AUTO.
    val autoDarkStartMinute: Int = 20 * 60,
    val autoDarkEndMinute: Int = 6 * 60,
    val salaryCycleStartDay: Int = 1,
    // Follow the real salary date: a month whose salary came early or late starts on the day it came
    // ([SalaryDates]). ON by default — a fixed day splits an early salary into the wrong month.
    val followSalaryDate: Boolean = true,
    // The owner did not know their salary day at setup ("It hasn't come yet"). The first salary credit sets
    // the day by itself, then [salaryDayFoundNotice] tells them once (the day number; 0 = nothing to tell).
    val salaryDayPending: Boolean = false,
    val salaryDayFoundNotice: Int = 0,
    // The per-month starts in force (derived from Salary income by SalaryCalendar; empty when not following).
    val salaryStarts: Map<java.time.YearMonth, java.time.LocalDate> = emptyMap(),
    val defaultLanding: DefaultLanding = DefaultLanding.TRANSACTIONS,
    val carryForwardEnabled: Boolean = false,
    // Carry-forward only counts from this anchor date onward (0 = no anchor → count everything), with an
    // optional opening balance as of that date. Fixes a hugely-negative carry-forward from incomplete history.
    val carryForwardAnchorEpochDay: Long = 0,
    val carryForwardOpeningMinor: Long = 0,
    val trashRetentionDays: Int = 30,
    val autoBackupEnabled: Boolean = false,
    // Minutes-of-day the daily Drive backup aims for (default 02:00 — a quiet overnight hour). WorkManager
    // runs it about once a day near this time, deferring while the device is offline (a backup needs a
    // connection) or dozing, then catching up. User-chosen via Settings; travels in the backup snapshot.
    val autoBackupMinuteOfDay: Int = 2 * 60,
    val smsCaptureEnabled: Boolean = false,
    val smsCaptureMode: SmsCaptureMode = SmsCaptureMode.AUTO_ADD,
    val hideCapturedInLists: Boolean = false,
    // Hide the summary widget's eye button so it's invisible-but-tappable (#3): others can't tell there's a
    // reveal control. Device-local widget pref — not part of the backup snapshot.
    val widgetEyeHidden: Boolean = false,
    // Smart Cycle / Cards feature master switch (PRD §4.7/§4.8). OFF by default → the app behaves exactly
    // as before (no cards, no "Paid with", no Cards tab). ON reveals the cards machinery. Travels in backup.
    val smartCycleEnabled: Boolean = false,
    // The day-of-month the Smart Cycle balance window restarts on. 0 = follow the salary day (the default,
    // so changing the salary day moves the cycle too); 1..31 = an explicit day the user picked when turning
    // Smart Cycle on (e.g. the day all their card bills have generated). Travels in backup.
    val smartCycleResetDay: Int = 0,
    // Whether the daily recurring-materialisation worker posts a "recurring added" notification, and the
    // minute-of-day it runs/notifies (#15). Device-local (like the widget-eye pref) — not in the backup
    // snapshot, so it never needs a snapshot-schema bump. ON at 09:00 by default = the prior behaviour.
    val recurringNotifyEnabled: Boolean = true,
    val recurringNotifyMinute: Int = 9 * 60,
    // The instrument a NEW expense pre-selects in "Paid with" (#2). null = the generic Bank. Device-local
    // (a payment-method id is meaningless across devices), so it's NOT in the backup snapshot. 0 in the
    // store means "unset" → null here.
    val defaultPaymentMethodId: Long? = null,
    // Notification capture (Phase 4): read transaction notifications from the apps in
    // [notificationCaptureApps] (package names). Device-local — the listener grant is per-device and an
    // app list is meaningless on another phone — so neither field is in the backup snapshot.
    val notificationCaptureEnabled: Boolean = false,
    val notificationCaptureApps: Set<String> = emptySet(),
    // The one-time "card spends rolled into the next cycle" dot on the timeline's › arrow. Once the user taps
    // forward to view that next cycle, it's dismissed FOR GOOD (a teaching nudge, not a persistent indicator).
    // Device-local UI state (like [widgetEyeHidden]) → deliberately NOT in the backup snapshot.
    val smartShiftBadgeSeen: Boolean = false,
    // The v1.56.0-1.64.0 "AI helper" switches (ai_enabled / ai_categorize / ai_insights) were removed in
    // v1.65.0 along with that feature, and their DataStore keys are still never read or written — a leftover
    // `true` on an upgraded phone must not switch anything on. The multi-currency helper below uses NEW key
    // names for exactly that reason. Do not reuse the old ones.
    //
    // ---- Currency ----
    // The single currency the whole ledger is kept in. Every stored `amountMinor` is minor units of THIS
    // currency; changing it re-labels and re-groups figures, it never rewrites one (see core/money/Money).
    // Travels in the backup snapshot — a restore onto a new phone must not silently switch the books to ₹.
    val baseCurrency: AppCurrency = AppCurrency.DEFAULT,
    // ---- AI currency conversion (BYOK) ----
    // Off unless the user turns it on AND supplies their own key. With it off the app makes no third-party
    // network call of any kind. Device-local, like every other credential-shaped setting: an API key and the
    // provider it belongs to are meaningless on someone else's phone, so none of these are in the snapshot.
    val aiConversionEnabled: Boolean = false,
    val aiProvider: AiProvider = AiProvider.DEFAULT,
    // Blank = use the provider's own default model, so a provider rotating its lineup needs no app update.
    val aiModel: String = "",
    // Fixed rates the user pinned, keyed "MYR:INR" → rate in micros. A pinned rate beats the AI outright:
    // it is the user's own number and needs no call. Device-local and small; kept out of the snapshot with
    // the rest of the AI block so the backup schema doesn't move for a preference this local.
    val manualRates: Map<String, Long> = emptyMap(),
) {
    /** The day the Smart Cycle window actually anchors on: the explicit reset day, else the salary day. */
    val effectiveSmartResetDay: Int
        get() = if (smartCycleResetDay in 1..31) smartCycleResetDay else salaryCycleStartDay
}

/**
 * All user preferences.
 *
 * The [DataStore] is injected rather than created from a `Context` delegate so **demo mode can point it at a
 * different file** (see `SettingsModule`) — demo settings never touch the real ones. The live file name is
 * unchanged, so existing installs keep their preferences.
 */
@Singleton
class SettingsRepository @Inject constructor(
    private val store: DataStore<Preferences>,
) {

    val settings: Flow<SettingsState> = store.data.map { prefs ->
        // Publish the salary calendar BEFORE emitting, so a screen recomputing its cycle on this emission
        // already sees the real salary dates (CycleUtils.windowFor reads them). Stale starts saved for a
        // different usual day are ignored until SalaryCalendar recomputes them.
        val salaryDay = prefs[Keys.SALARY_DAY] ?: 1
        val follow = prefs[Keys.FOLLOW_SALARY_DATE] ?: true
        val saved = SalaryDates.decode(prefs[Keys.SALARY_STARTS])
        val calendar = if (follow && saved.usualDay == salaryDay) saved else SalaryDates.Calendar()
        SalaryDates.publish(calendar)
        SettingsState(
            followSalaryDate = follow,
            salaryDayPending = prefs[Keys.SALARY_DAY_PENDING] ?: false,
            salaryDayFoundNotice = prefs[Keys.SALARY_DAY_FOUND] ?: 0,
            salaryStarts = calendar.starts,
            onboardingComplete = prefs[Keys.ONBOARDING_COMPLETE] ?: false,
            themeMode = prefs[Keys.THEME_MODE]?.toThemeMode() ?: ThemeMode.SYSTEM,
            dynamicColor = prefs[Keys.DYNAMIC_COLOR] ?: false,
            autoDarkStartMinute = prefs[Keys.AUTO_DARK_START] ?: (20 * 60),
            autoDarkEndMinute = prefs[Keys.AUTO_DARK_END] ?: (6 * 60),
            salaryCycleStartDay = prefs[Keys.SALARY_DAY] ?: 1,
            defaultLanding = prefs[Keys.DEFAULT_LANDING]?.toLanding() ?: DefaultLanding.TRANSACTIONS,
            carryForwardEnabled = prefs[Keys.CARRY_FORWARD] ?: false,
            carryForwardAnchorEpochDay = prefs[Keys.CARRY_FORWARD_ANCHOR] ?: 0,
            carryForwardOpeningMinor = prefs[Keys.CARRY_FORWARD_OPENING] ?: 0,
            trashRetentionDays = prefs[Keys.TRASH_RETENTION_DAYS] ?: 30,
            autoBackupEnabled = prefs[Keys.AUTO_BACKUP] ?: false,
            autoBackupMinuteOfDay = prefs[Keys.AUTO_BACKUP_MINUTE] ?: (2 * 60),
            smsCaptureEnabled = prefs[Keys.SMS_CAPTURE] ?: false,
            smsCaptureMode = prefs[Keys.SMS_CAPTURE_MODE]?.toCaptureMode() ?: SmsCaptureMode.AUTO_ADD,
            hideCapturedInLists = prefs[Keys.HIDE_CAPTURED] ?: false,
            widgetEyeHidden = prefs[Keys.WIDGET_EYE_HIDDEN] ?: false,
            smartCycleEnabled = prefs[Keys.SMART_CYCLE_ENABLED] ?: false,
            smartCycleResetDay = prefs[Keys.SMART_CYCLE_RESET_DAY] ?: 0,
            recurringNotifyEnabled = prefs[Keys.RECURRING_NOTIFY] ?: true,
            recurringNotifyMinute = prefs[Keys.RECURRING_NOTIFY_MINUTE] ?: (9 * 60),
            defaultPaymentMethodId = prefs[Keys.DEFAULT_PAYMENT_METHOD]?.takeIf { it > 0 },
            notificationCaptureEnabled = prefs[Keys.NOTIFICATION_CAPTURE] ?: false,
            notificationCaptureApps = prefs[Keys.NOTIFICATION_CAPTURE_APPS] ?: emptySet(),
            smartShiftBadgeSeen = prefs[Keys.SMART_SHIFT_BADGE_SEEN] ?: false,
            baseCurrency = AppCurrency.fromCodeOrDefault(prefs[Keys.BASE_CURRENCY]),
            aiConversionEnabled = prefs[Keys.AI_CONVERSION] ?: false,
            aiProvider = AiProvider.fromName(prefs[Keys.AI_PROVIDER]),
            aiModel = prefs[Keys.AI_MODEL].orEmpty(),
            manualRates = decodeRates(prefs[Keys.MANUAL_RATES]),
        )
    }

    suspend fun setOnboardingComplete(value: Boolean) = edit { it[Keys.ONBOARDING_COMPLETE] = value }
    suspend fun setThemeMode(mode: ThemeMode) = edit { it[Keys.THEME_MODE] = mode.name }
    suspend fun setAutoDarkWindow(startMinute: Int, endMinute: Int) = edit {
        it[Keys.AUTO_DARK_START] = startMinute.coerceIn(0, 1439)
        it[Keys.AUTO_DARK_END] = endMinute.coerceIn(0, 1439)
    }
    suspend fun setSalaryCycleStartDay(day: Int) = edit { it[Keys.SALARY_DAY] = day.coerceIn(1, 31) }
    suspend fun setFollowSalaryDate(value: Boolean) = edit { it[Keys.FOLLOW_SALARY_DATE] = value }
    suspend fun setSalaryDayPending(value: Boolean) = edit { it[Keys.SALARY_DAY_PENDING] = value }
    suspend fun setSalaryDayFoundNotice(day: Int) = edit { it[Keys.SALARY_DAY_FOUND] = day }
    /** Written only by SalaryCalendar: the starts derived from Salary income. Device-local, re-derived after a restore. */
    suspend fun setSalaryStarts(calendar: SalaryDates.Calendar) = edit { it[Keys.SALARY_STARTS] = SalaryDates.encode(calendar) }
    suspend fun setDefaultLanding(landing: DefaultLanding) = edit { it[Keys.DEFAULT_LANDING] = landing.name }
    suspend fun setCarryForwardEnabled(value: Boolean) = edit { it[Keys.CARRY_FORWARD] = value }
    suspend fun setCarryForwardAnchor(epochDay: Long) = edit { it[Keys.CARRY_FORWARD_ANCHOR] = epochDay }
    suspend fun setCarryForwardOpening(minor: Long) = edit { it[Keys.CARRY_FORWARD_OPENING] = minor }
    suspend fun setTrashRetentionDays(days: Int) = edit { it[Keys.TRASH_RETENTION_DAYS] = days.coerceIn(1, 365) }
    suspend fun setAutoBackupEnabled(value: Boolean) = edit { it[Keys.AUTO_BACKUP] = value }
    suspend fun setAutoBackupTime(minuteOfDay: Int) = edit { it[Keys.AUTO_BACKUP_MINUTE] = minuteOfDay.coerceIn(0, 1439) }
    suspend fun setSmsCaptureEnabled(value: Boolean) = edit { it[Keys.SMS_CAPTURE] = value }
    suspend fun setSmsCaptureMode(mode: SmsCaptureMode) = edit { it[Keys.SMS_CAPTURE_MODE] = mode.name }
    suspend fun setHideCapturedInLists(value: Boolean) = edit { it[Keys.HIDE_CAPTURED] = value }
    suspend fun setWidgetEyeHidden(value: Boolean) = edit { it[Keys.WIDGET_EYE_HIDDEN] = value }
    suspend fun setSmartCycleEnabled(value: Boolean) = edit { it[Keys.SMART_CYCLE_ENABLED] = value }
    /** 0 = follow the salary day; 1..31 = an explicit reset day. */
    suspend fun setSmartCycleResetDay(day: Int) = edit { it[Keys.SMART_CYCLE_RESET_DAY] = day.coerceIn(0, 31) }
    suspend fun setRecurringNotifyEnabled(value: Boolean) = edit { it[Keys.RECURRING_NOTIFY] = value }
    suspend fun setRecurringNotifyTime(minuteOfDay: Int) = edit { it[Keys.RECURRING_NOTIFY_MINUTE] = minuteOfDay.coerceIn(0, 1439) }
    /** Set the default "Paid with" instrument for new expenses (#2); null = generic Bank (stored as 0). */
    suspend fun setDefaultPaymentMethodId(id: Long?) = edit { it[Keys.DEFAULT_PAYMENT_METHOD] = id ?: 0L }
    /** Dismiss the one-time "spends rolled to next cycle" dot FOR GOOD (first forward-tap). Device-local. */
    suspend fun setSmartShiftBadgeSeen(value: Boolean) = edit { it[Keys.SMART_SHIFT_BADGE_SEEN] = value }
    suspend fun setNotificationCaptureEnabled(value: Boolean) = edit { it[Keys.NOTIFICATION_CAPTURE] = value }
    /**
     * Switch the currency the books are kept in. Nothing stored is rewritten — see [SettingsState.baseCurrency].
     * Callers refresh [com.spends.app.core.money.Money.displayCurrency] so widgets and notifications, which
     * format outside any composition, pick the new symbol up too.
     */
    suspend fun setBaseCurrency(currency: AppCurrency) = edit { it[Keys.BASE_CURRENCY] = currency.code }
    suspend fun setAiConversionEnabled(value: Boolean) = edit { it[Keys.AI_CONVERSION] = value }
    suspend fun setAiProvider(provider: AiProvider) = edit { it[Keys.AI_PROVIDER] = provider.name }
    suspend fun setAiModel(model: String) = edit { it[Keys.AI_MODEL] = model.trim() }

    /** Pin a fixed rate for [from] → [to] (micros), or clear it by passing null. */
    suspend fun setManualRate(from: String, to: String, rateMicros: Long?) = edit { prefs ->
        val key = "${from.uppercase()}:${to.uppercase()}"
        val updated = decodeRates(prefs[Keys.MANUAL_RATES]).toMutableMap()
        if (rateMicros == null) updated.remove(key) else updated[key] = rateMicros
        prefs[Keys.MANUAL_RATES] = encodeRates(updated)
    }

    /** Replace the watched-app package set for notification capture. */
    suspend fun setNotificationCaptureApps(packages: Set<String>) = edit { it[Keys.NOTIFICATION_CAPTURE_APPS] = packages }
    /** One-time seeding marker for the watched-app list: an EMPTY set must mean "the user un-ticked
     *  everything" (respected), not "never initialised" — so defaults are seeded exactly once. */
    suspend fun notificationAppsSeeded(): Boolean = store.data.first()[Keys.NOTIFICATION_CAPTURE_SEEDED] ?: false
    suspend fun markNotificationAppsSeeded() = edit { it[Keys.NOTIFICATION_CAPTURE_SEEDED] = true }

    /** Overwrite every preference from a restored snapshot. */
    suspend fun restore(state: SettingsState) {
        store.edit { prefs ->
            prefs[Keys.ONBOARDING_COMPLETE] = state.onboardingComplete
            prefs[Keys.THEME_MODE] = state.themeMode.name
            prefs[Keys.DYNAMIC_COLOR] = state.dynamicColor
            prefs[Keys.AUTO_DARK_START] = state.autoDarkStartMinute
            prefs[Keys.AUTO_DARK_END] = state.autoDarkEndMinute
            prefs[Keys.SALARY_DAY] = state.salaryCycleStartDay
            prefs[Keys.FOLLOW_SALARY_DATE] = state.followSalaryDate
            // The restored book brings its own salary day, so this phone no longer waits for one.
            prefs.remove(Keys.SALARY_DAY_PENDING)
            prefs[Keys.DEFAULT_LANDING] = state.defaultLanding.name
            prefs[Keys.CARRY_FORWARD] = state.carryForwardEnabled
            prefs[Keys.CARRY_FORWARD_ANCHOR] = state.carryForwardAnchorEpochDay
            prefs[Keys.CARRY_FORWARD_OPENING] = state.carryForwardOpeningMinor
            prefs[Keys.TRASH_RETENTION_DAYS] = state.trashRetentionDays
            prefs[Keys.AUTO_BACKUP] = state.autoBackupEnabled
            prefs[Keys.AUTO_BACKUP_MINUTE] = state.autoBackupMinuteOfDay
            prefs[Keys.HIDE_CAPTURED] = state.hideCapturedInLists
            prefs[Keys.SMART_CYCLE_ENABLED] = state.smartCycleEnabled
            prefs[Keys.SMART_CYCLE_RESET_DAY] = state.smartCycleResetDay
            prefs[Keys.BASE_CURRENCY] = state.baseCurrency.code
        }
    }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        store.edit(block)
    }

    private fun String.toThemeMode(): ThemeMode =
        runCatching { ThemeMode.valueOf(this) }.getOrDefault(ThemeMode.SYSTEM)

    private fun String.toLanding(): DefaultLanding =
        runCatching { DefaultLanding.valueOf(this) }.getOrDefault(DefaultLanding.TRANSACTIONS)

    /**
     * Manual rates serialise as "MYR:INR=18900000;USD:INR=83250000" — a flat string rather than a
     * `stringSetPreferencesKey`, because a Set has no defined order and this map is read and rewritten
     * whole. Malformed or out-of-range entries are dropped rather than throwing: a corrupted preference
     * must degrade to "no pinned rate", never take the settings flow down with it.
     */
    private fun decodeRates(raw: String?): Map<String, Long> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split(';').mapNotNull { entry ->
            val parts = entry.split('=')
            if (parts.size != 2) return@mapNotNull null
            val pair = parts[0].trim().uppercase().takeIf { it.matches(RATE_KEY) } ?: return@mapNotNull null
            val micros = parts[1].trim().toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            pair to micros
        }.toMap()
    }

    private fun encodeRates(rates: Map<String, Long>): String =
        rates.entries.joinToString(";") { "${it.key}=${it.value}" }

    private fun String.toCaptureMode(): SmsCaptureMode =
        runCatching { SmsCaptureMode.valueOf(this) }.getOrDefault(SmsCaptureMode.AUTO_ADD)

    private companion object {
        /** "MYR:INR" — three letters, colon, three letters. Anything else is not a currency pair. */
        val RATE_KEY = Regex("^[A-Z]{3}:[A-Z]{3}$")
    }

    private object Keys {
        val ONBOARDING_COMPLETE = booleanPreferencesKey("onboarding_complete")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val AUTO_DARK_START = intPreferencesKey("auto_dark_start_minute")
        val AUTO_DARK_END = intPreferencesKey("auto_dark_end_minute")
        val SALARY_DAY = intPreferencesKey("salary_cycle_start_day")
        val FOLLOW_SALARY_DATE = booleanPreferencesKey("follow_salary_date")
        val SALARY_DAY_PENDING = booleanPreferencesKey("salary_day_pending")
        val SALARY_DAY_FOUND = intPreferencesKey("salary_day_found_notice")
        val SALARY_STARTS = stringPreferencesKey("salary_starts")
        val DEFAULT_LANDING = stringPreferencesKey("default_landing")
        val CARRY_FORWARD = booleanPreferencesKey("carry_forward_enabled")
        val CARRY_FORWARD_ANCHOR = longPreferencesKey("carry_forward_anchor_epoch_day")
        val CARRY_FORWARD_OPENING = longPreferencesKey("carry_forward_opening_minor")
        val TRASH_RETENTION_DAYS = intPreferencesKey("trash_retention_days")
        val AUTO_BACKUP = booleanPreferencesKey("auto_backup_enabled")
        val AUTO_BACKUP_MINUTE = intPreferencesKey("auto_backup_minute_of_day")
        val SMS_CAPTURE = booleanPreferencesKey("sms_capture_enabled")
        val SMS_CAPTURE_MODE = stringPreferencesKey("sms_capture_mode")
        val HIDE_CAPTURED = booleanPreferencesKey("hide_captured_in_lists")
        val WIDGET_EYE_HIDDEN = booleanPreferencesKey("widget_eye_hidden")
        val SMART_CYCLE_ENABLED = booleanPreferencesKey("smart_cycle_enabled")
        val SMART_CYCLE_RESET_DAY = intPreferencesKey("smart_cycle_reset_day")
        val RECURRING_NOTIFY = booleanPreferencesKey("recurring_notify_enabled")
        val RECURRING_NOTIFY_MINUTE = intPreferencesKey("recurring_notify_minute")
        val DEFAULT_PAYMENT_METHOD = longPreferencesKey("default_payment_method_id")
        val NOTIFICATION_CAPTURE = booleanPreferencesKey("notification_capture_enabled")
        val NOTIFICATION_CAPTURE_APPS = stringSetPreferencesKey("notification_capture_apps")
        val NOTIFICATION_CAPTURE_SEEDED = booleanPreferencesKey("notification_capture_seeded")
        val SMART_SHIFT_BADGE_SEEN = booleanPreferencesKey("smart_shift_badge_seen")
        val BASE_CURRENCY = stringPreferencesKey("base_currency")
        val AI_CONVERSION = booleanPreferencesKey("ai_conversion_enabled")
        val AI_PROVIDER = stringPreferencesKey("ai_provider")
        val AI_MODEL = stringPreferencesKey("ai_model")
        val MANUAL_RATES = stringPreferencesKey("manual_fx_rates")
    }
}
