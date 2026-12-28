package boat.media

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** How the search page orders the titles to select from, and which it leaves out. */
class MediaRankingForSelectionTest {

    private fun movie(title: String, year: Int?, votes: Int?, originalTitle: String? = title) =
        MediaItem(title, originalTitle, year, MediaType.Movie).apply { voteCount = votes }

    private fun series(title: String, year: Int) = MediaItem(title, title, year, MediaType.Series)

    private fun rank(query: String, vararg items: MediaItem, year: Int? = null) =
        MediaRanking.rankForSelection(query, items.toList(), year)

    // the order

    @Test
    fun shouldSortMoviesOfTheSameNameByTheirRatings() {
        val short = movie("The Kuvelo", 1914, 3)
        val unrated = movie("The Kuvelo", 2023, 0)
        val known = movie("The Kuvelo", 2021, 500)

        assertThat(rank("the kuvelo", short, unrated, known)).containsExactly(known, short, unrated)
    }

    @Test
    fun shouldKeepABetterMatchBeforeAMoreOftenRatedMovie() {
        val exact = movie("The Kuvelo", 2014, 0)
        val longer = movie("The Kuvelo Returns", 2015, 90_000)
        val partOfTheWord = movie("The Kuvelos", 2016, 80_000)

        assertThat(rank("The Kuvelo", partOfTheWord, longer, exact)).containsExactly(exact, longer, partOfTheWord)
    }

    @Test
    fun shouldTreatATitleWithAndWithoutArticleAsEqual() {
        val known = movie("The Kuvelo", 2021, 90_000)
        val rare = movie("Kuvelo", 2016, 1)
        val other = movie("A Kuvelo", 2017, 50)

        for (query in listOf("Kuvelo", "The Kuvelo", "a kuvelo")) {
            assertThat(rank(query, rare, other, known)).describedAs(query).containsExactly(known, other, rare)
        }
    }

    @Test
    fun shouldPreferTheTypedSpellingIfTheRatingsDoNotDecide() {
        val withArticle = series("The Kuvelo", 2021)
        val without = series("Kuvelo", 2016)

        assertThat(rank("Kuvelo", withArticle, without)).containsExactly(without, withArticle)
        assertThat(rank("The Kuvelo", without, withArticle)).containsExactly(withArticle, without)
        assertThat(rank("Kuvelo", movie("The Kuvelo", 2021, 7), movie("Kuvelo", 2016, 7)).first().title).isEqualTo("Kuvelo")
    }

    @Test
    fun shouldOnlyIgnoreAnArticleAtTheStart() {
        val exact = movie("Kuvelo the Darim", 2016, 1)
        val without = movie("Kuvelo Darim", 2021, 90_000)

        assertThat(rank("Kuvelo the Darim", without, exact)).containsExactly(exact, without)
    }

    @Test
    fun shouldAlsoSortPartialMatchesWhichFitEquallyWell() {
        val rare = movie("Kuvelo Darim", 2001, 2)
        val known = movie("Kuvelo Pabi", 2002, 200)

        assertThat(rank("Kuvelo", rare, known)).containsExactly(known, rare)
    }

    @Test
    fun shouldTreatAMatchingOriginalTitleLikeTheTitle() {
        val byTitle = movie("Kuvelo", 2001, 2)
        val byOriginalTitle = movie("Some Darim", 2002, 200, originalTitle = "Kuvelo")

        assertThat(rank("Kuvelo", byTitle, byOriginalTitle)).containsExactly(byOriginalTitle, byTitle)
    }

    @Test
    fun shouldPutTheSearchedYearBeforeTheRatings() {
        val known = movie("Kuvelo", 2021, 90_000)
        val ofTheYear = movie("Kuvelo", 2014, 0)

        assertThat(rank("Kuvelo", known, ofTheYear, year = 2014)).containsExactly(ofTheYear, known)
    }

    @Test
    fun shouldKeepTheOrderOfTheDatabaseWithoutRatings() {
        // an older cache entry, or nobody rated them
        val first = movie("Kuvelo", 2001, null)
        val second = movie("Kuvelo", 2002, 0)
        val third = movie("Kuvelo", 2003, null)

        assertThat(rank("Kuvelo", first, second, third)).containsExactly(first, second, third)
    }

    @Test
    fun shouldKeepTheOrderOfSeries() {
        val first = series("Kuvelo", 2001)
        // even if one should have a number
        val second = series("Kuvelo", 2002).apply { voteCount = 500 }

        assertThat(rank("Kuvelo", first, second)).containsExactly(first, second)
    }

    @Test
    fun shouldKeepThePlaceOfASeriesBetweenMovies() {
        val rare = movie("Kuvelo", 2001, 1)
        val show = series("Kuvelo", 2002)
        val known = movie("Kuvelo", 2003, 900)

        assertThat(rank("Kuvelo", rare, show, known)).containsExactly(known, show, rare)
        assertThat(rank("Kuvelo", show, rare, known)).containsExactly(show, known, rare)
    }

    // what is left out

    @ParameterizedTest(name = "\"{0}\" doesn't find \"{1}\"")
    @CsvSource(
        "The Kuvelo, The Darim",
        "the kuvelo, Pabi and the Darim",
        "A Kuvelo, A Darim",
        "An Osugol, An Ivaki",
        "The Kuvelo of a Pabi, The Darim with a Lufi",
        "The Kuvelo, The",
        "The, Kuvelo",
        "Kuvala, A", // the letter is part of the word
        "The Man, The Woman", // part of a word, not its beginning
        "Kuvelo of Pabi, Lufi of Darim",
        "Kuvelo and Pabi, Lufi and Darim",
        "Kuvelo in the Pabi, Lufi in the Darim",
        "From Kuvelo to Pabi, From Lufi to Darim",
        "The Kuvelo, Of the",
        "The Kuvleo, The Darim", // misspelled: no result instead of an unrelated one
    )
    fun shouldLeaveOutATitleWhichOnlySharesFillerWords(query: String, title: String) {
        assertThat(rank(query, movie(title, 2019, 90_000))).isEmpty()
        assertThat(rank(query, series(title, 2019))).isEmpty()
    }

    @ParameterizedTest(name = "\"{0}\" finds \"{1}\"")
    @CsvSource(
        "The Kuvelo, Kuvelo",
        "Kuvelo, The Kuvelo",
        "The Kuvelo, A Kuvelo",
        "The Kuvelo, The Kuvelos", // more of the same word
        "The Kuvelos, The Kuvelo",
        "The, The", // only an article is searched for
        "A, A",
        "The The, The The",
        "The, The Darim",
        "Ana, An A", // written apart
        "The Kuvelo, Kuvelos",
        "Kuvelo of Pabi, Pabi", // a word besides them
        "From, From",
        "From, From Darim",
        "In and Of, Of",
        "It Kuvelo, It Darim", // short, but not a filler: it can be the whole title
        "Akuvelo, A Kuvelo",
        "Der Kuvelo, Der Darim", // only the English ones: "Die" is also a word of English titles
    )
    fun shouldKeepATitleWhichSharesMoreThanFillerWords(query: String, title: String) {
        assertThat(rank(query, movie(title, 2019, 0))).hasSize(1)
    }

    @Test
    fun shouldKeepATitleWhoseOriginalTitleOrAliasMatches() {
        val byOriginalTitle = movie("The Darim", 2019, 5, originalTitle = "Kuvelo")
        val byAlias = series("The Pabi", 2018).apply { aliases = listOf("The Kuvelo") }

        assertThat(rank("The Kuvelo", byOriginalTitle, byAlias)).containsExactlyInAnyOrder(byOriginalTitle, byAlias)
        assertThat(rank("Kuvelo", byAlias)).containsExactly(byAlias)
    }

    @Test
    fun shouldLeaveOutASharedArticleAlsoOfTheSearchedYear() {
        assertThat(rank("The Kuvelo", movie("The Darim", 2019, 5), year = 2019)).isEmpty()
    }

    // everything which takes the first result unattended

    @Test
    fun shouldNotChangeTheRankingOfTheRenamerAndTheQueue() {
        val rare = movie("The Kuvelo", 2001, 1)
        val known = movie("The Kuvelo", 2002, 900)
        val sharedArticle = movie("The Darim", 2003, 5)

        assertThat(MediaRanking.rankResults("The Kuvelo", listOf(sharedArticle, rare, known))).containsExactly(rare, known, sharedArticle)
    }
}
