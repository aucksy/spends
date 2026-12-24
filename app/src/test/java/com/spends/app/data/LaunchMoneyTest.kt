package com.spends.app.data

import com.google.common.truth.Truth.assertThat
import com.spends.app.core.CrashLog
import com.spends.app.core.calc.CalculatorEngine
import com.spends.app.core.time.DateUtils
import com.spends.app.data.importer.GenericAdapter
import com.spends.app.data.importer.SheetGrid
import com.spends.app.domain.model.TxnKind
import java.time.LocalDate
import org.junit.Test

class LaunchMoneyTest {
    @Test fun a_huge_amount_never_crashes() {
        val huge = CalculatorEngine.evaluate("9999999999*9999999999")
        assertThat(CalculatorEngine.toPositiveMinor(huge)).isNull()
        assertThat(CalculatorEngine.displayMinor(huge)).isEqualTo(0L)
        assertThat(CalculatorEngine.toPositiveMinor(CalculatorEngine.evaluate("1200+350"))).isEqualTo(155_000L)
    }

    @Test fun spends_own_export_reads_back() {
        val serial = (LocalDate.of(2026, 11, 12).toEpochDay() + 25569).toDouble()
        val r = GenericAdapter.parse(
            SheetGrid(
                "Spends",
                listOf(
                    listOf("Date", "Time", "Category", "Income (INR)", "Expenses (INR)", "Balance (INR)",
                        "Merchant / Payee", "Note", "Source", "Split details", "Created"),
                    listOf(serial, "09:30", "Food", null, 250.0, 750.0, "Sample Cafe", null, "SMS", null, serial),
                    listOf(serial, "09:00", "Salary", 1000.0, null, 1000.0, "Sample Ltd", null, "Manual", null, serial),
                ),
            ),
        )
        assertThat(r.isSpendsExport).isTrue()
        assertThat(r.issues).isEmpty()
        assertThat(r.transactions.map { it.kind }).containsExactly(TxnKind.EXPENSE, TxnKind.INCOME).inOrder()
        assertThat(r.transactions.map { it.amountMinor }).containsExactly(25_000L, 100_000L).inOrder()
        assertThat(DateUtils.toLocalDate(r.transactions[0].occurredAt)).isEqualTo(LocalDate.of(2026, 11, 12))
    }

    @Test fun a_us_file_keeps_one_date_order() {
        fun dates(vararg d: String) = GenericAdapter.parse(
            SheetGrid("S", listOf(listOf("Date", "Amount", "Category")) + d.map { listOf(it, 10.0, "Food") }),
        ).transactions.map { DateUtils.toLocalDate(it.occurredAt) }
        assertThat(dates("03/04/2024", "03/25/2024")).containsExactly(LocalDate.of(2024, 3, 4), LocalDate.of(2024, 3, 25)).inOrder()
        assertThat(dates("03/04/2024", "25/03/2024")).containsExactly(LocalDate.of(2024, 4, 3), LocalDate.of(2024, 3, 25)).inOrder()
    }

    @Test fun a_crash_note_never_quotes_data() {
        val t = CrashLog.traceOf(IllegalStateException("Rs 500 at Sample Cafe", RuntimeException("secret")))
        assertThat(t).contains("IllegalStateException")
        assertThat(t).contains("Caused by: java.lang.RuntimeException")
        assertThat(t).doesNotContain("Sample Cafe")
        assertThat(t).doesNotContain("secret")
    }
}
