package app.kyrn.ui.kit

object AvatarLogic {
    val PALETTE: IntArray = intArrayOf(
        0xFFF2B880.toInt(),
        0xFF9BC4F5.toInt(),
        0xFFC9B6F2.toInt(),
        0xFFA7E3B8.toInt(),
        0xFF7FD8CC.toInt(),
        0xFFF5D06B.toInt(),
        0xFFE6A6B8.toInt(),
        0xFFB8D7A3.toInt(),
        0xFF8FE3D6.toInt()
    )

    const val INITIALS_COLOR: Int = 0xFF0B1213.toInt()

    fun colorFor(pubkey: String): Int {
        val h = pubkey.trim().lowercase().hashCode() and Int.MAX_VALUE
        return PALETTE[h % PALETTE.size]
    }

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
