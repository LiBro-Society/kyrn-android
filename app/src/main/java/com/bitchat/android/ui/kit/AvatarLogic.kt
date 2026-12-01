package com.bitchat.android.ui.kit

/**
 * Pure rules behind [Avatar]: which colour a pubkey gets and which initials show.
 * Kept free of Compose so they are plain JVM-testable.
 */
object AvatarLogic {
    /** The design's person colours (ARGB). Initials on top are always [INITIALS_COLOR]. */
    val PALETTE: IntArray = intArrayOf(
        0xFFF2B880.toInt(), // amber
        0xFF9BC4F5.toInt(), // blue
        0xFFC9B6F2.toInt(), // violet
        0xFFA7E3B8.toInt(), // green
        0xFF7FD8CC.toInt(), // teal
        0xFFF5D06B.toInt(), // yellow
        0xFFE6A6B8.toInt(), // rose
        0xFFB8D7A3.toInt(), // sage
        0xFF8FE3D6.toInt()  // mint
    )

    /** Text colour on every avatar in both themes (#0B1213 in the design). */
    const val INITIALS_COLOR: Int = 0xFF0B1213.toInt()

    /** Same pubkey (any letter case) always gives the same colour. */
    fun colorFor(pubkey: String): Int {
        val h = pubkey.trim().lowercase().hashCode() and Int.MAX_VALUE
        return PALETTE[h % PALETTE.size]
    }

    /**
     * First letter of the first two words of the name, upper case ("Maya Okafor" gives "MO").
     * A blank name falls back to the first two characters of the pubkey; with neither, "?".
     */
    fun initials(name: String?, pubkey: String): String {
        val words = name.orEmpty().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isNotEmpty()) {
            return words.take(2).joinToString("") { firstSymbol(it) }.uppercase()
        }
        val key = pubkey.trim()
        if (key.isNotEmpty()) return key.take(2).uppercase()
        return "?"
    }

    private fun firstSymbol(word: String): String {
        val cp = word.codePointAt(0)
        return String(Character.toChars(cp))
    }
}
