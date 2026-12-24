package com.spends.app.data.importer

import com.spends.app.core.money.Money
import com.spends.app.core.time.DateUtils
import com.spends.app.domain.model.CategoryUsage
import com.spends.app.domain.model.TxnKind
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Best-effort adapter for an arbitrary single-sheet CSV/spreadsheet: auto-detects the Date / Amount
 * / Category / Type / Note columns from header keywords (PRD §4.13). The detected [Mapping] is shown
 * for the user to confirm before commit. A full manual column-remap UI is a follow-up.
 */
object GenericAdapter {

    data class Mapping(
        val headerRow: Int,
        val date: Int,
        val amount: Int,
        val category: Int,
        val type: Int,
        val note: Int,
        val headers: List<String>,
        /** Passbook layout: money in and money out in two columns, with no single Amount column. */
        val income: Int = -1,
        val expense: Int = -1,
    ) {
        val usable: Boolean get() = date >= 0 && (amount >= 0 || income >= 0 || expense >= 0)
    }

    private val DATE_FORMATS = listOf(
        "d MMM yyyy", "d MMMM yyyy", "yyyy-MM-dd", "dd/MM/yyyy", "d/M/yyyy",
        "dd-MM-yyyy", "d-M-yyyy", "MM/dd/yyyy", "dd-MMM-yyyy", "dd.MM.yyyy",
    ).map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }

    private val US_DATE = DateTimeFormatter.ofPattern("M/d/yyyy", Locale.ENGLISH)
    private val SLASH_DATE = Regex("(\\d{1,2})/(\\d{1,2})/\\d{4}")
    private const val EXCEL_EPOCH_OFFSET = 25569L
    private val EXCEL_DAYS = 20_000L..80_000L // 1954 to 2119: a real date, not an id or an amount

    fun detect(sheet: SheetGrid): Mapping {
        val headerRow = sheet.rows.indexOfFirst { row ->
            row.count { it is String && it.isNotBlank() } >= 2
        }.coerceAtLeast(0)
        val headers = (sheet.rows.getOrNull(headerRow) ?: emptyList()).map { (it as? String)?.trim().orEmpty() }
        val lower = headers.map { it.lowercase() }
        fun find(vararg keys: String, avoid: String? = null) = lower.indexOfFirst { h ->
            keys.any { h.contains(it) } && (avoid == null || !h.contains(avoid))
        }
        fun startsWith(vararg keys: String) = lower.indexOfFirst { h -> keys.any { h.startsWith(it) } }
        // Never "Value Date" / "Value Dt": with real Excel dates that column reads as ₹46,000 a row.
        val amount = lower.indexOfFirst { h ->
            listOf("amount", "amt", "value").any { h.contains(it) } && !h.contains("date") && !Regex("\\bdt\\b").containsMatchIn(h)
        }
        return Mapping(
            headerRow = headerRow,
            date = find("date", "when"),
            amount = amount,
            category = find("category", "tag", avoid = "type").let { if (it >= 0) it else find("category") },
            type = find("type", "kind", "direction"),
            note = find("note", "description", "payee", "merchant", "remark", "detail"),
            headers = headers,
            income = if (amount < 0) startsWith("income", "deposit", "credit") else -1,
            expense = if (amount < 0) startsWith("expense", "withdrawal", "debit") else -1,
        )
    }

    fun parse(sheet: SheetGrid, mapping: Mapping = detect(sheet)): ParsedImport {
        if (!mapping.usable) {
            return ParsedImport(emptyList(), emptyList(), listOf(ImportIssue(sheet.name, "Could not find Date and Amount columns")))
        }
        val transactions = mutableListOf<ParsedTransaction>()
        val issues = mutableListOf<ImportIssue>()
        val kindsByCategory = mutableMapOf<String, MutableSet<TxnKind>>()

        val dataRows = sheet.rows.drop(mapping.headerRow + 1)
        val formats = formatsFor(dataRows.map { it.getOrNull(mapping.date) })

        for (i in (mapping.headerRow + 1) until sheet.rows.size) {
            val row = sheet.rows[i]
            val label = "${sheet.name} r${i + 1}"
            if (row.all { it == null || (it is String && it.isBlank()) }) continue
            val occurredAt = parseDate(row.getOrNull(mapping.date), formats)
            if (occurredAt == null) {
                issues.add(ImportIssue(label, "Unreadable date")); continue
            }
            val moneyIn = amountToMinor(row.getOrNull(mapping.income)) ?: 0L
            val amount = when {
                mapping.amount >= 0 -> amountToMinor(row.getOrNull(mapping.amount))
                moneyIn != 0L -> moneyIn
                else -> amountToMinor(row.getOrNull(mapping.expense))
            }
            if (amount == null || amount == 0L) {
                issues.add(ImportIssue(label, "Unreadable amount")); continue
            }
            val kind = if (mapping.amount < 0) {
                if (moneyIn != 0L) TxnKind.INCOME else TxnKind.EXPENSE
            } else {
                kindFor(str(row.getOrNull(mapping.type)), amount)
            }
            val category = str(row.getOrNull(mapping.category))?.takeIf { it.isNotBlank() } ?: "Uncategorized"
            kindsByCategory.getOrPut(category) { mutableSetOf() }.add(kind)
            transactions.add(
                ParsedTransaction(
                    occurredAt = occurredAt,
                    kind = kind,
                    categoryName = category,
                    note = if (mapping.note >= 0) str(row.getOrNull(mapping.note)) else null,
                    amountMinor = kotlin.math.abs(amount),
                    sourceLabel = label,
                ),
            )
        }
        val categories = kindsByCategory.entries.map { (name, kinds) ->
            ImportedCategory(
                name = name,
                usage = if (kinds == setOf(TxnKind.INCOME)) CategoryUsage.INCOME
                else if (kinds.contains(TxnKind.INCOME)) CategoryUsage.BOTH else CategoryUsage.EXPENSE,
                excludeFromSpend = listOf("invest", "emi", "loan", "sip").any { name.lowercase().contains(it) },
            )
        }.sortedBy { it.name.lowercase() }
        // The three headers only Spends' own export has together.
        val own = mapping.amount < 0 && listOf("Merchant / Payee", "Split details", "Created").all { it in mapping.headers }
        return ParsedImport(transactions, categories, issues, isSpendsExport = own)
    }

    private fun str(cell: Any?): String? = when (cell) {
        null -> null
        is String -> cell.trim().ifEmpty { null }
        is Number -> { val d = cell.toDouble(); if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString() }
        else -> cell.toString().trim().ifEmpty { null }
    }

    private fun amountToMinor(cell: Any?): Long? = when (cell) {
        is Number -> Math.round(cell.toDouble() * 100.0)
        is String -> Money.parseToMinor(cell)
        else -> null
    }

    /**
     * One date order for the whole file. "03/04/2024" alone cannot say day-first or month-first, but if the
     * file also has a "03/25/2024" and never a "25/03/2024", it is month-first — reading it row by row mixed both.
     */
    private fun formatsFor(cells: List<Any?>): List<DateTimeFormatter> {
        val slashed = cells.mapNotNull { SLASH_DATE.matchEntire(str(it).orEmpty())?.destructured }
        val monthFirst = slashed.any { (_, second) -> second.toInt() > 12 } && slashed.none { (first, _) -> first.toInt() > 12 }
        return if (monthFirst) listOf(US_DATE) + DATE_FORMATS else DATE_FORMATS
    }

    private fun parseDate(cell: Any?, formats: List<DateTimeFormatter>): Long? {
        // Excel saves a real date as a day count from 30 Dec 1899; Spends' own export does too.
        if (cell is Number) {
            val serial = cell.toDouble().toLong()
            if (serial !in EXCEL_DAYS) return null
            return DateUtils.epochMillisFor(LocalDate.ofEpochDay(serial - EXCEL_EPOCH_OFFSET), 12, 0)
        }
        val value = str(cell) ?: return null
        for (fmt in formats) {
            try {
                return DateUtils.epochMillisFor(LocalDate.parse(value, fmt), 12, 0)
            } catch (e: Exception) {
                // try next format
            }
        }
        return null
    }

    private fun kindFor(type: String?, amount: Long): TxnKind {
        val t = type?.lowercase().orEmpty()
        // The app no longer has a "transfer" kind; any imported "transfer" row is treated as an expense.
        return when {
            t.contains("income") || t.contains("credit") -> TxnKind.INCOME
            else -> TxnKind.EXPENSE
        }
    }
}
