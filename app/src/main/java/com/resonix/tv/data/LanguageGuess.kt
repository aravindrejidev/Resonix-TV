package com.resonix.tv.data

import java.util.Locale

/**
 * Finds the language in the part of a subtitle file name that follows the movie's name:
 * "Film.en.srt", "Film.eng.srt", "Film.Malayalam.srt", "Film_ml_forced.srt" -> "en" / "ml".
 * The result is the two-letter code that the player and the "remember language" setting use.
 */
object LanguageGuess {

    /** "malayalam" -> "ml" (the English language names that Android knows). */
    private val byName: Map<String, String> by lazy {
        val map = HashMap<String, String>()
        for (code in Locale.getISOLanguages()) {
            val name = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH).lowercase()
            if (name.isNotEmpty() && name != code) map[name] = code
        }
        map
    }

    /** "mal" -> "ml", plus the older three-letter codes some tools write ("ger", "fre", "chi" ...). */
    private val byThreeLetters: Map<String, String> by lazy {
        val map = HashMap<String, String>()
        for (code in Locale.getISOLanguages()) {
            try {
                val three = Locale.forLanguageTag(code).getISO3Language()
                if (three.isNotEmpty()) map[three.lowercase()] = code
            } catch (e: Exception) {
                // a language without a three-letter code: skip it
            }
        }
        map.putAll(
            mapOf(
                "ger" to "de", "fre" to "fr", "chi" to "zh", "dut" to "nl", "cze" to "cs", "gre" to "el",
                "ice" to "is", "mac" to "mk", "may" to "ms", "per" to "fa", "rum" to "ro", "slo" to "sk",
                "wel" to "cy", "arm" to "hy", "baq" to "eu", "geo" to "ka", "alb" to "sq", "bur" to "my",
            ),
        )
        map
    }

    private val twoLetters: Set<String> by lazy { Locale.getISOLanguages().toSet() }

    /** The two-letter language code found in [suffix], or null when the name holds no language. */
    fun fromFileSuffix(suffix: String): String? {
        val tokens = suffix.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        for (token in tokens) {
            byName[token]?.let { return it }
            if (token.length == 3) byThreeLetters[token]?.let { return it }
            // Two letters ("en", "ml") are short enough to appear by chance in a long name:
            // trust them only when the suffix is short.
            if (token.length == 2 && tokens.size <= 3 && token in twoLetters) return token
        }
        return null
    }
}
