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
    private val ARTICLES = setOf("the", "a", "an")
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
        return scored(query, items, year, ignoreArticles = false).map { it.first }
    }

    /**
     * Like [rankResults], for a user who selects one of the [items]: those which only share an article with the [query]
     * are left out, and movies which fit equally well are sorted by how many users rated them. A series keeps its place
     * between them, there is no such number for those of TVDB.
     */
    internal fun rankForSelection(query: String, items: List<MediaItem>, year: Int? = null): List<MediaItem> =
        scored(query, items, year, ignoreArticles = true)
            .groupBy({ it.second }, { it.first }).values
            .flatMap(::moviesByVotes)

    private fun moviesByVotes(items: List<MediaItem>): List<MediaItem> {
        val movies = items.filter { it.type == MediaType.Movie }.sortedByDescending { it.voteCount ?: 0 }.iterator()
        return items.map { if (it.type == MediaType.Movie) movies.next() else it }
    }

    /** The [items] which fit the [query] with their score, the best first. */
    private fun scored(query: String, items: List<MediaItem>, year: Int?, ignoreArticles: Boolean): List<Pair<MediaItem, Double>> =
        items.map { it to calculateScore(query, it, year, ignoreArticles) }.filter { it.second > 0.0 }.sortedByDescending { it.second }

    private fun calculateScore(query: String, item: MediaItem, targetYear: Int?, ignoreArticles: Boolean): Double {
        val normalizedQuery = normalizeTitle(query)
        val queryWords = normalizedQuery.split(" ").filter { it.isNotBlank() }
        if (queryWords.isEmpty()) return 0.0

        val titleScore = scoreTitle(queryWords, normalizedQuery, item.title, ignoreArticles)
        val originalTitleScore = item.originalTitle?.let { scoreTitle(queryWords, normalizedQuery, it, ignoreArticles) } ?: 0.0
        // the search also finds a series under a name that isn't its title ("Jigoku Shoujo" for "Hell Girl"), the
        // alias has to keep it in the ranked results. Only an alias that is the whole query counts, a shared word does
        // not: "Gordon Ramsays Hoellenkueche" is an alias of "Hell's Kitchen" and would otherwise answer "Ramsays".
        val aliasScore = item.aliases.orEmpty()
            .filter { isSameName(it, normalizedQuery) }
            .maxOfOrNull { scoreTitle(queryWords, normalizedQuery, it, ignoreArticles) } ?: 0.0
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

    /**
     * True if [titleWords] and [queryWords] have nothing but an article in common, "The Kuvelo" and "The Darim". Not if
     * the query is only articles ("The The"), then they are what is searched for.
     */
    private fun shareOnlyAnArticle(queryWords: List<String>, titleWords: List<String>): Boolean {
        if (queryWords.all { it in ARTICLES }) return false
        val sharedWords = queryWords.filter { it in titleWords }
        return titleWords.all { it in ARTICLES } || (sharedWords.isNotEmpty() && sharedWords.all { it in ARTICLES })
    }

    private fun scoreTitle(queryWords: List<String>, normalizedQuery: String, rawTitle: String, ignoreArticles: Boolean): Double {
        val normalizedTitle = normalizeTitle(rawTitle)
        val titleWords = normalizedTitle.split(" ").filter { it.isNotBlank() }
        if (titleWords.isEmpty()) return 0.0

        val matchingWords = queryWords.count { qWord -> titleWords.contains(qWord) }
        // titles written apart or together, e.g. "Self/less" for "Selfless"
        val isSameWithoutSpaces = normalizedTitle.replace(" ", "") == normalizedQuery.replace(" ", "")
        val hasSubstringMatch = normalizedTitle.contains(normalizedQuery) || normalizedQuery.contains(normalizedTitle) || isSameWithoutSpaces
        // "The Kuvelos" for "The Kuvelo" shares more than the article, "The" for "The Kuvelo" doesn't
        val isPartOfTheOther = hasSubstringMatch && (isSameWithoutSpaces || titleWords.any { it !in ARTICLES })
        if (ignoreArticles && !isPartOfTheOther && shareOnlyAnArticle(queryWords, titleWords)) {
            return 0.0
        }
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
