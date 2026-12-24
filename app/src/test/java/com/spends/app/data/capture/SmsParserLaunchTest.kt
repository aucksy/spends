package com.spends.app.data.capture

import com.google.common.truth.Truth.assertThat
import com.spends.app.domain.model.TxnKind
import org.junit.Test

/** Invented texts in the shapes real Indian banks send. Every shop, person and number here is made up. */
class SmsParserLaunchTest {
    private fun parse(sender: String, body: String) = SmsParser.parse(sender, body, 1_790_000_000_000L)

    private fun assertTxn(sender: String, body: String, minor: Long, kind: TxnKind, shop: String?) {
        val p = parse(sender, body)
        assertThat(p.result).isEqualTo(SmsParser.Result.TRANSACTION)
        assertThat(p.amountMinor).isEqualTo(minor)
        assertThat(p.kind).isEqualTo(kind)
        if (shop != null) assertThat(p.merchant.orEmpty().lowercase()).contains(shop)
    }

    @Test fun icici_spend_with_an_emi_advert_is_a_spend() = assertTxn(
        "VM-ICICIT", "INR 6,499.00 spent using ICICI Bank Card XX1234 on 12-Nov-26 on SAMPLE STORE. Avl Limit: INR 1,00,000.00. " +
            "If not you, call 18000000/SMS BLOCK 1234 to 9000000000. To convert to EMI, visit example.com",
        649_900, TxnKind.EXPENSE, "sample store",
    )

    @Test fun hdfc_sent_names_the_payee() = assertTxn(
        "VM-HDFCBK", "Sent Rs.250.00\nFrom HDFC Bank A/C *1234\nTo SAMPLE CAFE\nOn 12/11/26\nRef 600000000001\nNot You? Call 18000000",
        25_000, TxnKind.EXPENSE, "sample cafe",
    )

    @Test fun sbi_bare_amount_is_read() = assertTxn(
        "VM-SBIUPI", "Dear UPI user A/C X1234 debited by 50.0 on date 12Nov26 trf to SAMPLE TEA Refno 600000000002. If not u? call 18000000. -SBI",
        5_000, TxnKind.EXPENSE, "sample tea",
    )

    @Test fun kotak_is_a_known_bank() = assertTxn(
        "VM-KOTAKB", "Sent Rs.120.00 from Kotak Bank AC X1234 to sampleshop@okaxis on 12-11-26.UPI Ref 600000000003. Not you, call 18000000",
        12_000, TxnKind.EXPENSE, null,
    )

    @Test fun a_real_spend_with_an_offer_footer_is_kept() = assertTxn(
        "VM-HDFCBK", "Rs.25,000.00 spent on HDFC Bank Card XX1234 at SAMPLE STORE on 12-Nov-26. Convert to EMI, choose tenure in the app.",
        2_500_000, TxnKind.EXPENSE, "sample store",
    )

    @Test fun money_sent_to_another_account_stays_an_expense() {
        val p = parse("VM-HDFCBK", "A/c XX9999 is credited for Rs.500.00 and debited from your HDFC Bank a/c XX1234 on 12-Nov-26")
        assertThat(p.kind).isEqualTo(TxnKind.EXPENSE)
    }

    @Test fun only_a_new_way_to_read_the_digits_counts_as_new() {
        assertThat(SmsParser.last4IsNewlyRead("Sent Rs.250.00 From HDFC Bank A/C *1234 To X")).isTrue()
        assertThat(SmsParser.last4IsNewlyRead("spent on Card XX1234 at X")).isFalse()
    }

    @Test fun a_loan_offer_is_not_a_payment() {
        val p = parse("VM-HDFCBK", "Get a pre-approved personal loan of Rs.5,00,000 credited to your HDFC Bank A/c in 10 seconds. Apply now: example.com T&C")
        assertThat(p.result).isNotEqualTo(SmsParser.Result.TRANSACTION)
    }

    @Test fun an_otp_is_not_a_payment() {
        val p = parse("VM-ICICIT", "123456 is your OTP for Rs 900.00 at SAMPLE STORE on ICICI Bank Card XX1234. Do not share it.")
        assertThat(p.result).isNotEqualTo(SmsParser.Result.TRANSACTION)
    }
}
