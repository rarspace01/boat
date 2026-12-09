package boat.rename

import java.text.Normalizer

/**
 * The season a file belongs to by the part of the show named in its title. Releases often number every part or sequel
 * of a show from season 1 on ("Bogabo Part II.S01E15", "Bogabo Nuk 2nd Gig.S01E18"), while the database has them as
 * seasons of one show whose names tell the part ("ボガボ PART2", "Bogabo Nuk 2nd GIG"). The words of the title which are
 * not in the name of the show ("part 2", "nuk 2 gig") have to be all in the name of exactly one season, that one is it.
 */
object NamedSeasons {

    /**
     * The season of a file whose [title] (the name in front of `SxxEyy`) names a part of the show, null if it names none
     * or several. [showTitles] are the names of the show, [seasonNames] the names of its seasons by their number.
     */
    fun seasonOf(title: String, showTitles: List<String>, seasonNames: Map<Int, String>): Int? {
        val extra = extraWords(title, showTitles)
        if (extra.isEmpty() || seasonNames.size < 2) return null
        return seasonNames.filterValues { words(it).containsAll(extra) }.keys.singleOrNull()
    }

    /**
     * The words of [title] which are not in the closest of the [showTitles], empty if it is just a name of the show. A word
     * counts as often as it is there: "Bogabo III Part III" of "Bogabo III" leaves "part 3".
     */
    fun extraWords(title: String, showTitles: List<String>): Set<String> {
        val titleWords = words(title)
        if (showTitles.isEmpty()) return titleWords.toSet()
        return showTitles.map { show ->
            val left = titleWords.toMutableList()
            words(show).forEach { left.remove(it) }
            left.toSet()
        }.minBy { it.size }
    }

    /**
     * The words of a name, lower case, numerals as digits ("III", "the Third", "3rd", "Ⅲ" are "3"), letters and digits
     * apart ("PART2" is "part 2"), other scripts apart from latin letters ("ボガボIII" is "ボガボ 3"), initials joined
     * ("S.A.C." is "sac").
     */
    internal fun words(name: String): List<String> {
        // "PARTⅢ" would be "PARTIII" in one word, the roman numeral characters are words of their own
        val text = Normalizer.normalize(name.replace(romanNumeralCharacter, " $0 "), Normalizer.Form.NFKC).lowercase()
            .replace(ordinalSuffix, "$1")
            .replace(letterDigitBoundary, " ")
            .replace(scriptBoundary, " ")
        val raw = text.split(nonWord).filter { it.isNotEmpty() }
        return withNumerals(joinInitials(raw))
    }

    // "S.A.C." splits into single letters, two or more of them in a row are one word. A single letter stays ("Bogabo x Nuk").
    private fun joinInitials(words: List<String>): List<String> {
        val result = mutableListOf<String>()
        var initials = ""
        fun flush() {
            if (initials.isNotEmpty()) result += initials
            initials = ""
        }
        words.forEach { word ->
            if (word.length == 1 && word[0].isLetter()) initials += word
            else {
                flush()
                result += word
            }
        }
        flush()
        return result
    }

    private fun withNumerals(words: List<String>): List<String> = words.foldIndexed(emptyList()) { index, result, word ->
        val numeral = numerals[word]
        when {
            numeral == null -> result + word
            index > 0 && words[index - 1] == "the" && word in ordinalWords -> result.dropLast(1) + numeral
            else -> result + numeral
        }
    }

    private val ordinalWords = listOf("second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")

    private val numerals: Map<String, String> =
        listOf("ii", "iii", "iv", "vi", "vii", "viii", "ix").zip(listOf(2, 3, 4, 6, 7, 8, 9)).associate { (roman, number) -> roman to number.toString() } +
                ordinalWords.mapIndexed { index, word -> word to (index + 2).toString() } +
                (1..20).associate { it.toString() to it.toString() } +
                (1..20).associate { "0$it" to it.toString() }

    private val romanNumeralCharacter = "[\\u2160-\\u2188]".toRegex()

    // "2nd" is "2", before letters and digits are split
    private val ordinalSuffix = "(?<![\\p{L}\\p{N}])(\\d+)(?:st|nd|rd|th)(?![\\p{L}\\p{N}])".toRegex()

    private val letterDigitBoundary = "(?<=\\p{L})(?=\\p{N})|(?<=\\p{N})(?=\\p{L})".toRegex()

    // between a latin letter (also "é") and a letter of another script
    private val scriptBoundary = "(?<=\\p{IsLatin})(?=[\\p{L}&&[^\\p{IsLatin}]])|(?<=[\\p{L}&&[^\\p{IsLatin}]])(?=\\p{IsLatin})".toRegex()

    private val nonWord = "[^\\p{L}\\p{N}]+".toRegex()
}
