package boat.media

import java.text.Normalizer
import kotlin.math.abs

/**
 * How well media items fit a search: the results of TMDB and TVDB are cached as they come and ranked when they are
 * read, so a change here applies to cached searches too. Pure, no lookups.
 */
object MediaRanking {
    private val DIACRITICS_PATTERN = "\\p{InCombiningDiacriticalMarks}+".toRegex()
    private val ACRONYM_PATTERN = "(?<=(?:^|[^a-zA-Z0-9]))(?:[a-zA-Z][.*]){1,}[a-zA-Z](?:[.*](?=[^a-zA-Z0-9]|$)|(?=[^a-zA-Z0-9]|$))".toRegex()
    private val NON_ALPHANUMERIC_PATTERN = "[^a-z0-9]+".toRegex()
    private val YEAR_SUFFIX_PATTERN = "\\s*\\((?:19|20)\\d{2}\\)$".toRegex()

    /**
     * Lowercase title without accents and punctuation, words separated by a single space.
     */
    fun normalizeTitle(input: String): String {
        val withoutAcronymDelimiters = input.replace(ACRONYM_PATTERN) { matchResult ->
            matchResult.value.replace("*", "").replace(".", "")
        }
        // strip accents, so Acuzuf matches Acúzuf
        return Normalizer.normalize(withoutAcronymDelimiters.replace("¢", "c").replace("²", "2").replace("³", "3"), Normalizer.Form.NFD)
            .replace(DIACRITICS_PATTERN, "")
            .lowercase()
            .replace(NON_ALPHANUMERIC_PATTERN, " ")
            .trim()
    }

    internal fun rankResults(query: String, items: List<MediaItem>, year: Int? = null): List<MediaItem> {
        val scored = items.map { item ->
            item to calculateScore(query, item, year)
        }.filter { it.second > 0.0 }
        return scored.sortedByDescending { it.second }.map { it.first }
    }

    private fun calculateScore(query: String, item: MediaItem, targetYear: Int? = null): Double {
        val normalizedQuery = normalizeTitle(query)
        val queryWords = normalizedQuery.split(" ").filter { it.isNotBlank() }
        if (queryWords.isEmpty()) return 0.0

        val titleScore = scoreTitle(queryWords, normalizedQuery, item.title)
        val originalTitleScore = item.originalTitle?.let { scoreTitle(queryWords, normalizedQuery, it) } ?: 0.0
        // the search also finds a series under a name that isn't its title ("Jigoku Shoujo" for "Hell Girl"), the
        // alias has to keep it in the ranked results. Only an alias that is the whole query counts, a shared word does
        // not: "Gordon Ramsays Hoellenkueche" is an alias of "Hell's Kitchen" and would otherwise answer "Ramsays".
        val aliasScore = item.aliases.orEmpty()
            .filter { isSameName(it, normalizedQuery) }
            .maxOfOrNull { scoreTitle(queryWords, normalizedQuery, it) } ?: 0.0
        var totalScore = maxOf(titleScore, originalTitleScore, aliasScore)
        if (totalScore <= 0.0) {
            return 0.0
        }

        if (targetYear != null && item.year != null) {
            if (item.year == targetYear) {
                totalScore += 200.0
            } else {
                val diff = abs(item.year - targetYear)
                totalScore -= diff * 20.0
            }
        }

        return maxOf(0.0, totalScore)
    }

    /** True if [rawTitle] is [normalizedQuery], written apart or together like "Self/less" and "Selfless". */
    private fun isSameName(rawTitle: String, normalizedQuery: String): Boolean {
        val normalizedTitle = normalizeTitle(rawTitle)
        return normalizedTitle == normalizedQuery || normalizedTitle.replace(" ", "") == normalizedQuery.replace(" ", "")
    }

    private fun scoreTitle(queryWords: List<String>, normalizedQuery: String, rawTitle: String): Double {
        val normalizedTitle = normalizeTitle(rawTitle)
        val titleWords = normalizedTitle.split(" ").filter { it.isNotBlank() }
        if (titleWords.isEmpty()) return 0.0

        val matchingWords = queryWords.count { qWord -> titleWords.contains(qWord) }
        // titles written apart or together, e.g. "Self/less" for "Selfless"
        val isSameWithoutSpaces = normalizedTitle.replace(" ", "") == normalizedQuery.replace(" ", "")
        val hasSubstringMatch = normalizedTitle.contains(normalizedQuery) || normalizedQuery.contains(normalizedTitle) || isSameWithoutSpaces
        if (matchingWords == 0 && !hasSubstringMatch) {
            return 0.0
        }

        var score = 0.0

        val titleWordCount = titleWords.size
        val queryWordCount = queryWords.size

        // Found words (b) is the most important factor
        score += matchingWords * 1000.0

        // Ratio of matched query words
        val queryMatchRatio = matchingWords.toDouble() / queryWordCount
        score += queryMatchRatio * 500.0

        if (matchingWords == queryWordCount) {
            score += 500.0 // All query words matched in title
        }

        // Exact match
        if (normalizedTitle == normalizedQuery || isSameWithoutSpaces) {
            score += 1000.0
        }

        // Word count comparison:
        // Prefer results that have the same number of words (titleWordCount == matchingWords or titleWordCount == queryWordCount)
        // If a (titleWordCount) and b (matchingWords) is the same, it's a perfect fit.
        // Otherwise penalize higher number of extra words in title (a > b)
        val extraWords = titleWordCount - matchingWords
        if (extraWords == 0) {
            score += 200.0 // Perfect fit: every word in the title was matched
        } else if (extraWords > 0) {
            score -= extraWords * 50.0
        }

        // Substring / prefix bonuses for tie breaking
        if (normalizedTitle.contains(normalizedQuery)) {
            score += 50.0
        }
        if (normalizedQuery.contains(normalizedTitle)) {
            score += 30.0
        }
        if (normalizedTitle.startsWith(normalizedQuery)) {
            score += 20.0
        }

        return maxOf(0.0, score)
    }

    /** Whether [item] is called [name], by its title, original title or an alias; TVDB's year suffix doesn't count. */
    internal fun isCalled(item: MediaItem, name: String): Boolean {
        val normalizedName = normalizeTitle(name)
        if (normalizedName.isEmpty()) return false
        // TVDB tells remakes apart with the year in the title, "Daca (2021)"
        return (listOfNotNull(item.title, item.originalTitle) + item.aliases.orEmpty())
            .any { isSameName(it.replace(YEAR_SUFFIX_PATTERN, ""), normalizedName) }
    }
}
