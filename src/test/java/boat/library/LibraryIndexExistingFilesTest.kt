package boat.library

import boat.releases.TorrentType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

internal class LibraryIndexExistingFilesTest {

    private val cloudFileService: CloudFileService = mockk(relaxed = true)
    private lateinit var libraryIndex: LibraryIndex

    private val existingMovies = listOf(
        "Italian.Job.2003.1080p.mkv",
        "Htizik.2007.720p.mkv",
        "It.2017.1080p.mkv",
        "Ivakisaka {tmdb-27205}.mkv",
        "Im Sitak Hzec {tmdb-1}.mkv",
        "Igi Suri Menopul {tmdb-2}.mkv",
        "Iko Dubu (2010) {tmdb-4}.1080p.dub-de.mp4",
        "Iko Dubu (2010) {tmdb-4}.1080p.dub-de.de.srt",
    )

    @BeforeEach
    fun setUp() {
        every { cloudFileService.getFilesInPath(any()) } returns emptyList()
        libraryIndex = LibraryIndex(cloudFileService)
        val moviesPath = libraryIndex.letterFolderOf("I", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns existingMovies.map { moviesPath + it }
    }

    @Test
    fun shouldFindNoFilesForEmptySearch() {
        assertThat(libraryIndex.findExistingFiles(listOf(""))).isEmpty()
        assertThat(libraryIndex.findExistingFiles(listOf("   "))).isEmpty()
    }

    @Test
    fun shouldMatchWholeWordsOnly() {
        assertThat(libraryIndex.findExistingFiles(listOf("It"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("It 2017"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Job"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Itali"))).isEmpty()
    }

    @Test
    fun shouldStillWantTheOriginalOfADubbedVersion() {
        assertThat(libraryIndex.findExistingFilesOf("Iko Dubu", "{tmdb-4}")).isEmpty()
        assertThat(libraryIndex.findExistingFilesOf("Iko Dubu", "{tmdb-4}", withDubbed = true)).hasSize(2)
    }

    @Test
    fun shouldMatchCaseInsensitive() {
        assertThat(libraryIndex.findExistingFiles(listOf("italian JOB"))).hasSize(1)
    }

    @Test
    fun shouldFindTitlesWithApostropheWithoutOneInTheLibrary() {
        assertThat(libraryIndex.findExistingFiles(listOf("I'm Sitak Hzec"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Im Sitak Hzec"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Igi Suri Menopul"))).hasSize(1)
    }

    @Test
    fun shouldFindAccentedAndLigatureTitlesWithoutAccents() {
        val moviesPath = libraryIndex.letterFolderOf("A", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(
            moviesPath + "Æon Flux (2005) {tmdb-1}.mkv",
            moviesPath + "École (2010) {tmdb-2}.mkv",
        )

        assertThat(libraryIndex.findExistingFiles(listOf("Aeon Flux"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Æon Flux"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Ecole"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("école"))).hasSize(1)
    }

    @Test
    fun shouldFindFilesWithApostropheForASearchWithout() {
        val moviesPath = libraryIndex.letterFolderOf("D", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Doce Levu Up {tmdb-3}.mkv")

        val found = libraryIndex.findExistingFiles(listOf("Doce Levu Up"))

        assertThat(found).hasSize(1)
        assertThat(found.single()).contains("Doce Levu Up")
    }

    @Test
    fun shouldMatchRemoteMediaId() {
        assertThat(libraryIndex.findExistingFiles(listOf("{tmdb-27205}"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("{tmdb-2720}"))).isEmpty()
    }

    @Test
    fun shouldListTheFilesBeforeTheFirstRefresh() {
        assertThat(libraryIndex.findExistingFiles(listOf("It"))).hasSize(1)
    }

    @Test
    fun shouldFindTheFilesOfAnyNameOnce() {
        assertThat(libraryIndex.findExistingFiles(listOf("Ivakisaka", "{tmdb-27205}", "{tmdb-1}"))).hasSize(2)
    }

    @Test
    fun shouldSearchTheNewListingOnceAFolderWasListedAgain() {
        val moviesPath = libraryIndex.letterFolderOf("O", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Opave.2010.mkv")
        assertThat(libraryIndex.findExistingFiles(listOf("Opave"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Opave's Etifan"))).isEmpty()

        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Opave.2010.mkv", moviesPath + "Opaves Etifan.2012.mkv")
        libraryIndex.refresh(listOf(moviesPath))

        assertThat(libraryIndex.findExistingFiles(listOf("Opave's Etifan")).single()).endsWith("/Movies/O/Opaves Etifan.2012.mkv")
    }

    @Test
    fun shouldCheckAQueuedEpisodeForTheEpisodeNotForTheSeries() {
        val seriesPath = libraryIndex.letterFolderOf("D", TorrentType.SERIES_SHOWS)
        every { cloudFileService.getFilesInPath(seriesPath) } returns listOf(
            "Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv",
            "Dobi {tvdb-1}/Season 1/Dobi.S01E02-E03.mkv",
            "Dobi {tvdb-1}/Dobi.S02E01.mkv",
        ).map { seriesPath + it }

        fun episode(season: Int, episode: Int?) = libraryIndex.findExistingFilesOf("Dobi", "{tvdb-1}", season, episode)

        assertThat(episode(1, 1)).hasSize(1)
        assertThat(episode(1, 3)).hasSize(1)
        assertThat(episode(1, 4)).isEmpty()
        assertThat(episode(2, 1)).hasSize(1)
        assertThat(episode(2, 2)).isEmpty()
        assertThat(episode(1, null)).hasSize(2)
        assertThat(episode(3, null)).isEmpty()
    }

    @Test
    fun shouldNotCountTheFilesOfAnotherTitleOfTheSameNameWithAnotherId() {
        val moviesPath = libraryIndex.letterFolderOf("N", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(
            "Nuk Bogabo (2001) {tmdb-120}/Nuk Bogabo (2001) {tmdb-120}.mkv",
            "Nuk Bogabo (1978) {tmdb-123}/Nuk Bogabo (1978) {tmdb-123}.mkv",
            "Nuk.Bogabo.1978.1080p.mkv",
        ).map { moviesPath + it }

        val found = libraryIndex.findExistingFilesOf("Nuk Bogabo", "{tmdb-123}")

        // the remake has another id, a file without an id can't be told apart
        assertThat(found.map { it.substringAfterLast('/') }).containsExactly("Nuk Bogabo (1978) {tmdb-123}.mkv", "Nuk.Bogabo.1978.1080p.mkv")
    }

    @Test
    fun shouldNotCountTheShowOfAnotherSeriesOfTheSameName() {
        val seriesPath = libraryIndex.letterFolderOf("D", TorrentType.SERIES_SHOWS)
        every { cloudFileService.getFilesInPath(seriesPath) } returns listOf(
            "Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv",
            "Dobi (2017) {tvdb-2}/Season 1/Dobi.S01E01.mkv",
        ).map { seriesPath + it }

        assertThat(libraryIndex.findExistingFilesOf("Dobi", "{tvdb-2}").single()).contains("{tvdb-2}")
        assertThat(libraryIndex.findExistingFilesOf("Dobi", "{tvdb-3}")).isEmpty()
    }

    @Test
    fun shouldCountAFileWithAnIdOfTheOtherDatabase() {
        // a series moves from its TMDB id to its TVDB id, the ids of two databases can't be compared
        assertThat(LibraryIndex.isOfAnotherTitle("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv", "{tmdb-5}")).isFalse()
        assertThat(LibraryIndex.isOfAnotherTitle("Movies/D/Dobi (2001) {tmdb-120}.mkv", "tmdb-120")).isFalse()
        assertThat(LibraryIndex.isOfAnotherTitle("Movies/D/Dobi (2001) {tmdb-120}.mkv", "{TMDB-12}")).isTrue()
        assertThat(LibraryIndex.isOfAnotherTitle("Movies/D/Dobi (2001) {tmdb-120}.mkv", null)).isFalse()
        assertThat(LibraryIndex.isOfAnotherTitle("Movies/D/Dobi.2001.mkv", "{tmdb-12}")).isFalse()
    }

    @Test
    fun shouldNotCountTheOtherMoviesOrAShowOfTheSameNameForAMovie() {
        // like a search for the movie of 1978 finds the movies and the show which start like it
        val moviesPath = libraryIndex.letterFolderOf("N", TorrentType.MOVIES)
        val seriesPath = libraryIndex.letterFolderOf("N", TorrentType.SERIES_SHOWS)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(
            "Nuk Bogabo The Fana (2001) {tmdb-120}.1080p.mkv",
            "Nuk Bogabo (1978) {tmdb-123}.mkv",
        ).map { moviesPath + it }
        every { cloudFileService.getFilesInPath(seriesPath) } returns listOf(
            "Nuk Bogabo The Kevu {tvdb-367}/Season 1/Nuk Bogabo The Kevu.S01E01.mkv",
            "Nuk Bogabo Unnamed/Season 1/Nuk Bogabo Unnamed.S01E01.mkv",
        ).map { seriesPath + it }

        val found = libraryIndex.findExistingFilesOf("Nuk Bogabo", "{tmdb-123}", type = TorrentType.MOVIES)

        assertThat(found.map { it.substringAfterLast('/') }).containsExactly("Nuk Bogabo (1978) {tmdb-123}.mkv")
        // without the type a show with a TVDB id may be a series moved from its TMDB id
        assertThat(libraryIndex.findExistingFilesOf("Nuk Bogabo", "{tmdb-123}")).hasSize(3)
    }

    @Test
    fun shouldTellTheTitleOfAFileByItsTypeAndIds() {
        val show = "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv"
        val movie = "Movies/D/Dobi (2001) {tmdb-120}.mkv"
        // a movie: any other id, and any show, is another title
        assertThat(LibraryIndex.isOfAnotherTitle(show, "{tmdb-5}", TorrentType.MOVIES)).isTrue()
        assertThat(LibraryIndex.isOfAnotherTitle("Series-Shows/D/Dobi/Season 1/Dobi.S01E01.mkv", "{tmdb-5}", TorrentType.MOVIES)).isTrue()
        assertThat(LibraryIndex.isOfAnotherTitle(movie, "{tmdb-120}", TorrentType.MOVIES)).isFalse()
        // a series: a movie is another title, the id of the other database may be the same show
        assertThat(LibraryIndex.isOfAnotherTitle(movie, "{tvdb-1}", TorrentType.SERIES_SHOWS)).isTrue()
        assertThat(LibraryIndex.isOfAnotherTitle(show, "{tmdb-5}", TorrentType.SERIES_SHOWS)).isFalse()
        assertThat(LibraryIndex.isOfAnotherTitle("Series-Shows/D/Dobi {tmdb-5}/Season 1/Dobi.S01E01.mkv", "{tvdb-1}", TorrentType.SERIES_SHOWS)).isFalse()
        assertThat(LibraryIndex.isOfAnotherTitle(show, "{tvdb-2}", TorrentType.SERIES_SHOWS)).isTrue()
        // a TVDB id is a series, a movie with a TMDB id isn't it
        assertThat(LibraryIndex.isOfAnotherTitle(movie, "{tvdb-1}")).isTrue()
    }
}
