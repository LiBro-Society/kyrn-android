package app.kyrn.feed

import java.util.Locale

object ForYouTopics {
    const val MAX_TOPICS_PER_POST = 6
    const val MIN_TOPIC_LEN = 2
    const val MAX_TOPIC_LEN = 32

    private val HASHTAG_REGEX = Regex("(?<![\\p{L}\\p{N}_])#([\\p{L}\\p{N}_]{2,32})")
    private val WORD_SPLIT = Regex("[^\\p{L}]+")

    private val EN_STOPWORDS = setOf("the", "and", "that", "this", "with", "for", "from", "have", "are", "you", "not", "but")
    private val ES_STOPWORDS = setOf("que", "los", "las", "para", "por", "una", "con", "del", "como", "pero", "muy", "todo")
    private val PT_STOPWORDS = setOf("que", "para", "com", "uma", "nao", "não", "mais", "como", "isso", "muito", "voce", "você")
    private val FR_STOPWORDS = setOf("les", "des", "une", "pour", "dans", "avec", "pas", "est", "que", "sur", "plus", "tout")
    private val DE_STOPWORDS = setOf("der", "die", "das", "und", "nicht", "mit", "ist", "ein", "eine", "für", "auf", "auch")
    private val ID_MS_STOPWORDS = setOf("yang", "dan", "ini", "untuk", "dengan", "tidak", "dari", "ada", "bisa", "akan", "atau", "juga")

    fun normalizeTopic(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim().removePrefix("#").lowercase(Locale.ROOT)
        if (trimmed.length !in MIN_TOPIC_LEN..MAX_TOPIC_LEN) return null
        if (!trimmed.all { it.isLetterOrDigit() || it == '_' }) return null
        return trimmed
    }

    fun extractHashtags(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        for (match in HASHTAG_REGEX.findAll(text)) {
            val norm = normalizeTopic(match.groupValues[1]) ?: continue
            out.add(norm)
            if (out.size >= MAX_TOPICS_PER_POST) break
        }
        return out.toList()
    }

    fun detectLanguageHint(text: String?): String? {
        if (text.isNullOrBlank()) return null
        var hiraganaKatakana = 0
        var hangul = 0
        var cjk = 0
        var arabic = 0
        var cyrillic = 0
        var devanagari = 0
        var thai = 0
        var latin = 0

        for (ch in text) {
            val code = ch.code
            when {
                code in 0x3040..0x30FF -> hiraganaKatakana++
                code in 0xAC00..0xD7AF || code in 0x1100..0x11FF -> hangul++
                code in 0x4E00..0x9FFF -> cjk++
                code in 0x0600..0x06FF -> arabic++
                code in 0x0400..0x04FF -> cyrillic++
                code in 0x0900..0x097F -> devanagari++
                code in 0x0E00..0x0E7F -> thai++
                (ch in 'a'..'z' || ch in 'A'..'Z' || code in 0x00C0..0x024F) -> latin++
            }
        }

        if (hiraganaKatakana >= 2) return "ja"
        if (hangul >= 2) return "ko"
        if (cjk >= 3 && hiraganaKatakana == 0) return "zh"
        if (arabic >= 4) return "ar"
        if (cyrillic >= 4) return "ru"
        if (devanagari >= 4) return "hi"
        if (thai >= 4) return "th"
        if (latin < 12) return null

        val words = text.lowercase(Locale.ROOT).split(WORD_SPLIT).filter { it.length >= 3 }
        if (words.size < 3) return null
        val scores = mapOf(
            "en" to words.count { it in EN_STOPWORDS },
            "es" to words.count { it in ES_STOPWORDS },
            "pt" to words.count { it in PT_STOPWORDS },
            "fr" to words.count { it in FR_STOPWORDS },
            "de" to words.count { it in DE_STOPWORDS },
            "id" to words.count { it in ID_MS_STOPWORDS }
        )
        val best = scores.maxByOrNull { it.value } ?: return null
        return if (best.value >= 2) best.key else null
    }
}
