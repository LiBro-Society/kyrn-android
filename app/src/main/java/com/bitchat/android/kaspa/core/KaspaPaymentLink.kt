package com.bitchat.android.kaspa.core

/**
 * Builds the `kaspa:` payment link that is handed to the user's installed wallet.
 * Format: `kaspa:<address>` or `kaspa:<address>?amount=<KAS>` (amount in KAS with a '.' point).
 *
 * Amounts are whole numbers of sompi (1 KAS = 100,000,000 sompi); no floating point is used and
 * the link never depends on the phone's locale. Kaspium (checked in its kaspa_uri.dart) parses
 * `amount` as a plain decimal and rejects a comma. It also parses `label` and `message`, but no
 * place that shows them was found, so we do not send them.
 */
object KaspaPaymentLink {
    const val SOMPI_PER_KAS = 100_000_000L
    private const val MAX_DECIMALS = 8
    private const val MAX_SOMPI = 1_000_000_000L * SOMPI_PER_KAS // sanity cap

    /**
     * Smallest tip we offer. Kaspa's storage-mass rule (KIP-9) makes very small outputs
     * unpayable: one output of v sompi alone costs about 10^12 / v mass units against a standard
     * limit of 100,000, so 0.2 KAS already uses half of it. This is derived from the formula, not
     * measured on the network; the wallet remains the final authority.
     */
    const val MIN_TIP_SOMPI = 20_000_000L // 0.2 KAS

    private val AMOUNT_REGEX = Regex("^[0-9]+([.,][0-9]{1,8})?$")

    /** Parses typed text like "5", "0.25" or "1,5" into sompi; null if not a plain positive number. */
    fun parseAmountSompi(input: String): Long? {
        val s = input.trim()
        if (!AMOUNT_REGEX.matches(s)) return null
        val parts = s.replace(',', '.').split('.')
        val whole = parts[0].trimStart('0').ifEmpty { "0" }
        if (whole.length > 10) return null // far above the cap; also avoids overflow
        val frac = (parts.getOrNull(1) ?: "").padEnd(MAX_DECIMALS, '0')
        val sompi = whole.toLong() * SOMPI_PER_KAS + frac.toLong()
        return sompi.takeIf { it in 1..MAX_SOMPI }
    }

    /** "1.5" for 150,000,000; trailing zeros dropped; always a '.' point. */
    fun formatKas(sompi: Long): String {
        val whole = sompi / SOMPI_PER_KAS
        val frac = (sompi % SOMPI_PER_KAS).toString().padStart(MAX_DECIMALS, '0').trimEnd('0')
        return if (frac.isEmpty()) whole.toString() else "$whole.$frac"
    }

    /**
     * The link, or null if [address] is not a valid mainnet address or [amountSompi] is not in
     * [MIN_TIP_SOMPI]..cap. A null amount gives an address-only link.
     */
    fun build(address: String, amountSompi: Long? = null): String? {
        if (!KaspaAddress.isValid(address)) return null
        if (amountSompi == null) return address
        if (amountSompi < MIN_TIP_SOMPI || amountSompi > MAX_SOMPI) return null
        return "$address?amount=${formatKas(amountSompi)}"
    }
}
