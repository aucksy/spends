package com.spends.app.data.capture

/** What kind of instrument a financial SMS sender represents (drives kind classification). */
enum class InstitutionType { BANK, CREDIT_CARD, WALLET, LOAN, PAYMENT_APP }

data class Institution(val name: String, val type: InstitutionType)

/**
 * Maps an Indian bank SMS sender id to a known institution (PRD §4.3, parser-fixtures-and-allowlist).
 * Senders look like `VM-SBICRD`, `JK-IDFCFB`, `AD-AXISBK-S` — a rotating 2-letter telco/DLT prefix,
 * the bank "header", and an optional `-S/-T/-P` DLT suffix. We match on the **header only**.
 * Anything not in the map is treated as non-financial and ignored.
 */
object SenderAllowlist {

    private val byHeader: Map<String, Institution> = buildMap {
        // Bank / UPI accounts
        put("IDFCFB", Institution("IDFC First Bank", InstitutionType.BANK))
        put("AXISBK", Institution("Axis Bank", InstitutionType.BANK))
        put("SBIUPI", Institution("SBI", InstitutionType.BANK))
        // Credit cards
        put("SBICRD", Institution("SBI Card", InstitutionType.CREDIT_CARD))
        put("INDUSB", Institution("IndusInd Bank", InstitutionType.CREDIT_CARD))
        put("ICICIT", Institution("ICICI Bank", InstitutionType.CREDIT_CARD))
        put("ICICIB", Institution("ICICI Bank", InstitutionType.CREDIT_CARD))
        put("ONECRD", Institution("OneCard", InstitutionType.CREDIT_CARD))
        put("BOBONE", Institution("OneCard", InstitutionType.CREDIT_CARD))
        put("YESBNK", Institution("Yes Bank", InstitutionType.CREDIT_CARD))
        put("YESUNI", Institution("Yes Bank", InstitutionType.CREDIT_CARD))
        put("AMEXIN", Institution("American Express", InstitutionType.CREDIT_CARD))
        put("MYAMEX", Institution("American Express", InstitutionType.CREDIT_CARD))
        put("RBLCRD", Institution("RBL Bank", InstitutionType.CREDIT_CARD))
        put("RBLBNK", Institution("RBL Bank", InstitutionType.CREDIT_CARD))
        put("HDFCBK", Institution("HDFC Bank", InstitutionType.CREDIT_CARD))
        put("HDFCBN", Institution("HDFC Bank", InstitutionType.CREDIT_CARD))
        put("PNBCCD", Institution("PNB", InstitutionType.CREDIT_CARD))
        put("PNBRTS", Institution("PNB", InstitutionType.CREDIT_CARD))
        put("PNBSMS", Institution("PNB", InstitutionType.CREDIT_CARD))
        // Loan
        put("LNTFIN", Institution("L&T Finance", InstitutionType.LOAN))
        // Wallets / payment apps
        put("IPAYTM", Institution("Paytm", InstitutionType.WALLET))
        put("PAYTMB", Institution("Paytm", InstitutionType.WALLET))
        put("PYTMBK", Institution("Paytm", InstitutionType.WALLET))
        put("MOBIKW", Institution("MobiKwik", InstitutionType.WALLET))
        put("CREDIN", Institution("CRED", InstitutionType.PAYMENT_APP))
        // ---- More Indian banks (24 Dec 2026, for the public launch). Matched exactly, and review-only. ----
        put("SBIINB", Institution("SBI", InstitutionType.BANK))
        put("CBSSBI", Institution("SBI", InstitutionType.BANK))
        put("ATMSBI", Institution("SBI", InstitutionType.BANK))
        put("SBIPSG", Institution("SBI", InstitutionType.BANK))
        put("SBYONO", Institution("SBI", InstitutionType.BANK))
        put("SBIBNK", Institution("SBI", InstitutionType.BANK))
        put("KOTAKB", Institution("Kotak Mahindra Bank", InstitutionType.BANK))
        put("BOBTXN", Institution("Bank of Baroda", InstitutionType.BANK))
        put("BOBSMS", Institution("Bank of Baroda", InstitutionType.BANK))
        put("CANBNK", Institution("Canara Bank", InstitutionType.BANK))
        put("UNIONB", Institution("Union Bank of India", InstitutionType.BANK))
        put("BOIIND", Institution("Bank of India", InstitutionType.BANK))
        put("BOIBNK", Institution("Bank of India", InstitutionType.BANK))
        put("CENTBK", Institution("Central Bank of India", InstitutionType.BANK))
        put("INDBNK", Institution("Indian Bank", InstitutionType.BANK))
        put("IOBCHN", Institution("Indian Overseas Bank", InstitutionType.BANK))
        put("IDBIBK", Institution("IDBI Bank", InstitutionType.BANK))
        put("FEDBNK", Institution("Federal Bank", InstitutionType.BANK))
        put("FEDFIB", Institution("Federal Bank", InstitutionType.BANK))
        put("FEDSMS", Institution("Federal Bank", InstitutionType.BANK))
        put("FEDSCP", Institution("Federal Bank", InstitutionType.BANK))
        put("AUBANK", Institution("AU Small Finance Bank", InstitutionType.BANK))
        put("BDNSMS", Institution("Bandhan Bank", InstitutionType.BANK))
        put("CUBANK", Institution("City Union Bank", InstitutionType.BANK))
        put("CUBLTD", Institution("City Union Bank", InstitutionType.BANK))
        put("AIRBNK", Institution("Airtel Payments Bank", InstitutionType.BANK))
        put("HSBCIN", Institution("HSBC", InstitutionType.BANK))
        // ---- Malaysia (multi-currency) ----
        // Malaysian senders are alphabetic short-codes rather than India's DLT header format, so they
        // arrive intact through headerOf(). Their alerts are written in English and use "RM"/"MYR", which
        // SmsParser's foreign-amount pass reads; conversion to the ledger's currency happens downstream.
        put("MAYBANK", Institution("Maybank", InstitutionType.BANK))
        put("MBBEZY", Institution("Maybank", InstitutionType.BANK))
        put("CIMB", Institution("CIMB Bank", InstitutionType.BANK))
        put("CIMBBANK", Institution("CIMB Bank", InstitutionType.BANK))
        put("PBEBANK", Institution("Public Bank", InstitutionType.BANK))
        put("PUBLICBANK", Institution("Public Bank", InstitutionType.BANK))
        put("RHBBANK", Institution("RHB Bank", InstitutionType.BANK))
        put("RHB", Institution("RHB Bank", InstitutionType.BANK))
        put("HLBANK", Institution("Hong Leong Bank", InstitutionType.BANK))
        put("HLB", Institution("Hong Leong Bank", InstitutionType.BANK))
        put("AMBANK", Institution("AmBank", InstitutionType.BANK))
        put("BANKISLAM", Institution("Bank Islam", InstitutionType.BANK))
        put("BSN", Institution("BSN", InstitutionType.BANK))
        put("OCBC", Institution("OCBC", InstitutionType.BANK))
        put("UOB", Institution("UOB", InstitutionType.BANK))
        put("HSBC", Institution("HSBC", InstitutionType.BANK))
        put("STANCHART", Institution("Standard Chartered", InstitutionType.BANK))
        put("TNGDIGITAL", Institution("Touch 'n Go eWallet", InstitutionType.WALLET))
        put("TNG", Institution("Touch 'n Go eWallet", InstitutionType.WALLET))
        put("BOOST", Institution("Boost", InstitutionType.WALLET))
        put("GRABPAY", Institution("GrabPay", InstitutionType.WALLET))
    }

    /**
     * RCS business chats and Truecaller verified senders show a FRIENDLY name ("Axis Bank",
     * "SBI Card") instead of the DLT header ("AX-AXISBK") — this maps those names (normalized:
     * uppercase, alphanumerics only) to the same institutions. Notification capture only; the SMS
     * path never consults it. Institution names/types mirror [byHeader] exactly so both sources of
     * the same alert classify identically (and dedupe hashes line up).
     */
    private val byDisplayName: Map<String, Institution> = buildMap {
        put("AXISBANK", Institution("Axis Bank", InstitutionType.BANK))
        put("IDFCFIRSTBANK", Institution("IDFC First Bank", InstitutionType.BANK))
        put("IDFCFIRST", Institution("IDFC First Bank", InstitutionType.BANK))
        put("SBI", Institution("SBI", InstitutionType.BANK))
        put("STATEBANKOFINDIA", Institution("SBI", InstitutionType.BANK))
        put("SBIBANK", Institution("SBI", InstitutionType.BANK))
        put("SBICARD", Institution("SBI Card", InstitutionType.CREDIT_CARD))
        put("SBICARDS", Institution("SBI Card", InstitutionType.CREDIT_CARD))
        // The issuer's legal name, "SBI Cards and Payment Services Ltd" (SERVICES + LTD stripped).
        put("SBICARDSANDPAYMENT", Institution("SBI Card", InstitutionType.CREDIT_CARD))
        put("INDUSINDBANK", Institution("IndusInd Bank", InstitutionType.CREDIT_CARD))
        put("INDUSIND", Institution("IndusInd Bank", InstitutionType.CREDIT_CARD))
        put("ICICIBANK", Institution("ICICI Bank", InstitutionType.CREDIT_CARD))
        put("ICICI", Institution("ICICI Bank", InstitutionType.CREDIT_CARD))
        put("ONECARD", Institution("OneCard", InstitutionType.CREDIT_CARD))
        put("YESBANK", Institution("Yes Bank", InstitutionType.CREDIT_CARD))
        put("AMERICANEXPRESS", Institution("American Express", InstitutionType.CREDIT_CARD))
        put("AMEX", Institution("American Express", InstitutionType.CREDIT_CARD))
        put("RBLBANK", Institution("RBL Bank", InstitutionType.CREDIT_CARD))
        put("HDFCBANK", Institution("HDFC Bank", InstitutionType.CREDIT_CARD))
        put("HDFC", Institution("HDFC Bank", InstitutionType.CREDIT_CARD))
        put("PNB", Institution("PNB", InstitutionType.CREDIT_CARD))
        put("PUNJABNATIONALBANK", Institution("PNB", InstitutionType.CREDIT_CARD))
        put("LTFINANCE", Institution("L&T Finance", InstitutionType.LOAN))
        put("LANDTFINANCE", Institution("L&T Finance", InstitutionType.LOAN))
        put("PAYTM", Institution("Paytm", InstitutionType.WALLET))
        put("PAYTMBANK", Institution("Paytm", InstitutionType.WALLET))
        put("PAYTMPAYMENTSBANK", Institution("Paytm", InstitutionType.WALLET))
        put("MOBIKWIK", Institution("MobiKwik", InstitutionType.WALLET))
        put("CRED", Institution("CRED", InstitutionType.PAYMENT_APP))
        // More Indian banks: the names their verified chats show.
        put("KOTAK", Institution("Kotak Mahindra Bank", InstitutionType.BANK))
        put("KOTAKBANK", Institution("Kotak Mahindra Bank", InstitutionType.BANK))
        put("KOTAKMAHINDRABANK", Institution("Kotak Mahindra Bank", InstitutionType.BANK))
        put("BANKOFBARODA", Institution("Bank of Baroda", InstitutionType.BANK))
        put("CANARABANK", Institution("Canara Bank", InstitutionType.BANK))
        put("UNIONBANKOFINDIA", Institution("Union Bank of India", InstitutionType.BANK))
        put("UNIONBANK", Institution("Union Bank of India", InstitutionType.BANK))
        put("BANKOFINDIA", Institution("Bank of India", InstitutionType.BANK))
        put("CENTRALBANKOFINDIA", Institution("Central Bank of India", InstitutionType.BANK))
        put("INDIANBANK", Institution("Indian Bank", InstitutionType.BANK))
        put("INDIANOVERSEASBANK", Institution("Indian Overseas Bank", InstitutionType.BANK))
        put("IDBIBANK", Institution("IDBI Bank", InstitutionType.BANK))
        put("FEDERALBANK", Institution("Federal Bank", InstitutionType.BANK))
        put("AUBANK", Institution("AU Small Finance Bank", InstitutionType.BANK))
        put("AUSMALLFINANCEBANK", Institution("AU Small Finance Bank", InstitutionType.BANK))
        put("BANDHANBANK", Institution("Bandhan Bank", InstitutionType.BANK))
        put("CITYUNIONBANK", Institution("City Union Bank", InstitutionType.BANK))
        put("AIRTELPAYMENTSBANK", Institution("Airtel Payments Bank", InstitutionType.BANK))
        // Malaysian display names, for RCS/Truecaller business chats (mirrors byHeader exactly so both
        // sources of the same alert classify identically and their dedupe hashes line up).
        put("MAYBANK", Institution("Maybank", InstitutionType.BANK))
        put("MALAYANBANKING", Institution("Maybank", InstitutionType.BANK))
        put("CIMB", Institution("CIMB Bank", InstitutionType.BANK))
        put("PUBLICBANK", Institution("Public Bank", InstitutionType.BANK))
        put("RHB", Institution("RHB Bank", InstitutionType.BANK))
        put("HONGLEONG", Institution("Hong Leong Bank", InstitutionType.BANK))
        put("AMBANK", Institution("AmBank", InstitutionType.BANK))
        put("BANKISLAM", Institution("Bank Islam", InstitutionType.BANK))
        put("OCBC", Institution("OCBC", InstitutionType.BANK))
        put("UOB", Institution("UOB", InstitutionType.BANK))
        put("HSBC", Institution("HSBC", InstitutionType.BANK))
        put("STANDARDCHARTERED", Institution("Standard Chartered", InstitutionType.BANK))
        put("TOUCHNGO", Institution("Touch 'n Go eWallet", InstitutionType.WALLET))
        put("TOUCHNGOEWALLET", Institution("Touch 'n Go eWallet", InstitutionType.WALLET))
        put("BOOST", Institution("Boost", InstitutionType.WALLET))
        put("GRABPAY", Institution("GrabPay", InstitutionType.WALLET))
    }

    /** Extract the bank "header" from a sender id, or null for numeric / unrecognisable senders. */
    fun headerOf(sender: String?): String? {
        if (sender.isNullOrBlank()) return null
        var h = sender.trim().uppercase()
        if (h.all { it.isDigit() || it == '+' }) return null // plain phone number
        h = h.replace(Regex("[-_][A-Z]$"), "")                // drop trailing -S/-T/-P/-G DLT suffix
        Regex("^[A-Z]{2}[-_](.+)$").find(h)?.let { h = it.groupValues[1] } // drop telco prefix
        h = h.replace(Regex("[^A-Z0-9]"), "")
        return h.takeIf { it.length >= 3 && !it.all { c -> c.isDigit() } }
    }

    fun lookup(sender: String?): Institution? = headerOf(sender)?.let { byHeader[it] }

    /**
     * Notification-capture lookup: try the SMS header form first (many RCS bank chats still show
     * "AX-AXISBK"), then fall back to the friendly business name. Null → not a tracked financial
     * sender, exactly like [lookup].
     */
    fun lookupSenderOrName(senderOrTitle: String?): Institution? {
        lookup(senderOrTitle)?.let { return it }
        val normalized = senderOrTitle?.trim()?.uppercase()?.replace(Regex("[^A-Z0-9]"), "")
            ?.takeIf { it.isNotBlank() } ?: return null
        byDisplayName[normalized]?.let { return it }
        // Real RBM/Truecaller agent names vary ("Axis Bank Ltd", "HDFC Bank Cards", "SBI Card Alerts") —
        // retry with up to three common trailing tokens stripped, exact-matching the table after each strip so a
        // random business can never fuzzy-match into a bank.
        var n = normalized
        repeat(3) {
            val suffix = NAME_SUFFIXES.firstOrNull { n.length > it.length && n.endsWith(it) } ?: return null
            n = n.removeSuffix(suffix)
            byDisplayName[n]?.let { return it }
        }
        return null
    }

    /** Trailing tokens RBM agent names append to the bare brand (longest first so LIMITED wins over LTD). */
    private val NAME_SUFFIXES = listOf(
        "TRANSACTIONS", "LIMITED", "OFFICIAL", "SERVICES", "UPDATES", "ALERTS", "ALERT",
        "INDIA", "CARDS", "CARD", "BANK", "LTD",
    )

    /**
     * Translate a notification sender/title into a sender string [SmsParser] accepts, or null when
     * it isn't a tracked financial sender. Header-form senders pass through unchanged (so an RCS
     * twin of an SMS produces the IDENTICAL parse and dedupe hash); friendly names map to that
     * institution's canonical header. Everything downstream — parse, prompt intents, the editor's
     * re-parse — then behaves exactly as if the alert were an SMS from that institution.
     */
    fun canonicalSenderFor(senderOrTitle: String?): String? {
        if (lookup(senderOrTitle) != null) return senderOrTitle
        val inst = lookupSenderOrName(senderOrTitle) ?: return null
        // First header registered for this institution = its canonical header.
        return byHeader.entries.firstOrNull { it.value.name == inst.name && it.value.type == inst.type }?.key
    }
}
