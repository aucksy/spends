package com.spends.app.data.capture

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Ignore must stick (owner, 24 Dec 2026: "it just keeps coming back"), and must never hide a different payment. */
class IgnoredAlertsTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private fun entry(hash: String, relaxed: String, body: String = "b1") = IgnoredAlerts.Entry(hash, relaxed, body, now)

    @Test fun the_same_alert_is_recognised_for_good() {
        assertThat(IgnoredAlerts.matches(listOf(entry("h", "r")), "h", "r", "other", now + 90 * day)).isTrue()
    }

    @Test fun the_twin_that_lost_its_reference_is_recognised_both_ways() {
        assertThat(IgnoredAlerts.matches(listOf(entry("h", "r")), "r", "r", "other", now)).isTrue()
        assertThat(IgnoredAlerts.matches(listOf(entry("r", "r")), "h", "r", "other", now)).isTrue()
    }

    @Test fun a_second_payment_with_its_own_reference_still_asks() {
        assertThat(IgnoredAlerts.matches(listOf(entry("h1", "r")), "h2", "r", "other", now)).isFalse()
    }

    @Test fun the_same_text_counts_for_a_week_only() {
        val saved = listOf(entry("h", "r", "same"))
        assertThat(IgnoredAlerts.matches(saved, "x", "y", "same", now + 6 * day)).isTrue()
        assertThat(IgnoredAlerts.matches(saved, "x", "y", "same", now + 8 * day)).isFalse()
    }

    @Test fun saved_entries_read_back_and_junk_is_dropped() {
        val saved = listOf(entry("h", "r"), entry("h2", "r2"))
        assertThat(IgnoredAlerts.decode(IgnoredAlerts.encode(saved) + "\njunk|x")).isEqualTo(saved)
        assertThat(IgnoredAlerts.decode(null)).isEmpty()
    }

    @Test fun one_shop_is_one_shop_across_sender_names_and_spellings() {
        assertThat(SilencedAlert.identity("HDFCBK|blinkit|EXPENSE")).isEqualTo(SilencedAlert.identity("HDFCBN|BLINKIT|EXPENSE"))
        assertThat(SilencedAlert.identity("HDFCBK|blinkit|EXPENSE")).isNotEqualTo(SilencedAlert.identity("HDFCBK|blinkit|INCOME"))
        assertThat(SilencedAlert.identity("HDFCBK|blinkit|EXPENSE")).isNotEqualTo(SilencedAlert.identity("ICICIB|blinkit|EXPENSE"))
    }
}
