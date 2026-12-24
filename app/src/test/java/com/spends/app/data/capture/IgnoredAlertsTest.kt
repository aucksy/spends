package com.spends.app.data.capture

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Ignore must stick (owner, 24 Dec 2026: "it just keeps coming back"), and must never hide a different payment. */
class IgnoredAlertsTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private fun entry(hash: String, relaxed: String, body: String = "b1") = IgnoredAlerts.Entry(hash, relaxed, body, now)

    private fun match(saved: IgnoredAlerts.Entry, hash: String, relaxed: String, body: String = "other", at: Long = now) =
        IgnoredAlerts.match(listOf(saved), hash, relaxed, body, at)

    @Test fun the_same_reference_is_recognised_for_good() {
        assertThat(match(entry("h", "r"), "h", "r", at = now + 90 * day)).isEqualTo(IgnoredAlerts.Match.SAME)
    }

    @Test fun a_possible_twin_goes_to_review_and_is_never_dropped() {
        assertThat(match(entry("h", "r"), "r", "r")).isEqualTo(IgnoredAlerts.Match.SIMILAR)
        assertThat(match(entry("r", "r"), "h", "r")).isEqualTo(IgnoredAlerts.Match.SIMILAR)
    }

    @Test fun two_equal_fares_on_one_card_with_no_reference_are_not_the_same_payment() {
        assertThat(match(entry("r", "r", "metro"), "r", "r", "cafe")).isEqualTo(IgnoredAlerts.Match.SIMILAR)
    }

    @Test fun a_second_payment_with_its_own_reference_still_asks() {
        assertThat(match(entry("h1", "r"), "h2", "r")).isEqualTo(IgnoredAlerts.Match.NONE)
    }

    @Test fun the_same_text_counts_for_a_week_only() {
        assertThat(match(entry("h", "r", "same"), "x", "y", "same", now + 6 * day)).isEqualTo(IgnoredAlerts.Match.SAME)
        assertThat(match(entry("h", "r", "same"), "x", "y", "same", now + 8 * day)).isEqualTo(IgnoredAlerts.Match.NONE)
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

    @Test fun an_alert_with_no_shop_takes_one_more_ignore() {
        fun row(key: String, n: Int) = SilencedAlert.decode(com.spends.app.data.db.entity.IgnoredPatternEntity(key, n, now))
        val bank = SenderAllowlist.lookup("HDFCBK")!!.name.lowercase()
        assertThat(row("HDFCBK|blinkit|EXPENSE", 2).isSilenced).isTrue()
        assertThat(row("HDFCBK|$bank|EXPENSE", 2).isSilenced).isFalse()
        assertThat(row("HDFCBK|$bank|EXPENSE", 3).isSilenced).isTrue()
    }
}
