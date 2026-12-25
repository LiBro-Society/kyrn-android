package app.kyrn.kaspa.core

object KaspaPaymentLink {
    const val SOMPI_PER_KAS = 100_000_000L
    private const val MAX_DECIMALS = 8
    private const val MAX_SOMPI = 1_000_000_000L * SOMPI_PER_KAS

    const val MIN_TIP_SOMPI = 20_000_000L

    private val AMOUNT_REGEX = Regex("^[0-9]+([.,][0-9]{1,8})?$")

    fun parseAmountSompi(input: String): Long? {
        val s = input.trim()
        if (!AMOUNT_REGEX.matches(s)) return null
        val parts = s.replace(',', '.').split('.')
        val whole = parts[0].trimStart('0').ifEmpty { "0" }
        if (whole.length > 10) return null
        val frac = (parts.getOrNull(1) ?: "").padEnd(MAX_DECIMALS, '0')
        val sompi = whole.toLong() * SOMPI_PER_KAS + frac.toLong()
        return sompi.takeIf { it in 1..MAX_SOMPI }
    }

    fun formatKas(sompi: Long): String {
        val whole = sompi / SOMPI_PER_KAS
        val frac = (sompi % SOMPI_PER_KAS).toString().padStart(MAX_DECIMALS, '0').trimEnd('0')
        return if (frac.isEmpty()) whole.toString() else "$whole.$frac"
    }

    fun build(address: String, amountSompi: Long? = null): String? {
        if (!KaspaAddress.isValid(address)) return null
        if (amountSompi == null) return address
        if (amountSompi < MIN_TIP_SOMPI || amountSompi > MAX_SOMPI) return null
        return "$address?amount=${formatKas(amountSompi)}"
    }
}
