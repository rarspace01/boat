package boat.savings

import boat.download.QueuedTorrentResult
import boat.download.TransferCommands
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.rename.VideoInfo
import boat.search.SearchHit
import boat.search.TorrentSearchEngineService
import boat.search.TorrentSearchEngineService.SearchResult
import boat.transfer.QualityUpgrade
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

internal class SmallerReleasesTest {
    private val search: TorrentSearchEngineService = mockk()
    private val media: MediaProxyService = mockk(relaxed = true)
    private val commands: TransferCommands = mockk()
    private val releases = SmallerReleases(search, media, commands)
    private val answers = mutableMapOf<String, SearchResult>()
    private val searched = mutableListOf<String>()

    private fun hit(name: String, gigabytes: Double) =
        SearchHit(name = name, sizeInMB = gigabytes * 1e9 / 1024 / 1024, magnetUri = "magnet:?xt=urn:btih:%040x".format(name.hashCode()))

    private fun finds(text: String, vararg hits: SearchHit) = answers.set(text, SearchResult(hits.toList(), couldSearch = true))

    @BeforeEach
    fun setUp() {
        every { search.searchOnly(any(), any(), any(), any()) } answers {
            searched += firstArg<String>()
            val wanted = arg<(SearchHit) -> Boolean>(3)
            answers[firstArg()]?.let { SearchResult(it.torrents.filter(wanted), it.couldSearch) } ?: SearchResult(emptyList(), couldSearch = true)
        }
        every { media.findByRemoteMediaId("{tvdb-1}", any(), any()) } returns MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}")
        every { media.findByRemoteMediaId("{tmdb-5}", any(), any()) } returns MediaItem("Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-5}")
        every { media.seriesImdbIdOf(any(), any()) } returns null
        every { media.airedEpisodes(any(), any()) } returns setOf(1 to 1, 1 to 2)
    }

    private fun video(vararg episodes: Int, gigabytes: Double = 6.0, seconds: Double = 2700.0) =
        ExaminedVideo(LibraryVideo("a.mkv", (gigabytes * 1e9).toLong(), episodes.toList()), VideoInfo(width = 1920, height = 1080, codec = "h264", bitrate = 18_000_000, durationSeconds = seconds))

    private val episodes = listOf(video(1), video(2))
    private val season = LibraryEntry("{tvdb-1}", "Dobi", null, 1, episodes.map { it.video })
    private val movieVideo = video(gigabytes = 18.0, seconds = 7200.0)
    private val movie = LibraryEntry("{tmdb-5}", "Arapef", 2009, null, listOf(movieVideo.video))

    @Test
    fun `should not search the episodes if a season pack fits`() {
        finds("Dobi S01", hit("Dobi S01 1080p x265", 4.0), hit("Dobi S01E01 1080p x265", 2.0))

        val found = releases.of(season, episodes, SavingsOptions()) {}!!

        assertThat(found.map { it.name }).containsExactly("Dobi S01 1080p x265")
        assertThat(searched).containsExactly("Dobi S01")
    }

    @Test
    fun `should search the episodes one by one without a pack`() {
        finds("Dobi S01E02", hit("Dobi S01E02 1080p x265", 2.0), hit("Dobi S01 1080p x265", 2.0), hit("Dobi S01E01 1080p x265", 2.0))
        var searches = 0

        val found = releases.of(season, episodes, SavingsOptions()) { searches++ }!!

        assertThat(found.map { it.name to it.episodes }).containsExactly("Dobi S01E02 1080p x265" to listOf(2))
        assertThat(searched).containsExactly("Dobi S01", "Dobi S01E01", "Dobi S01E02")
        assertThat(searches).isEqualTo(3)
    }

    @Test
    fun `should take only releases which name the movie`() {
        finds("Arapef 2009", hit("Arapef 2009 1080p x265", 5.0), hit("Opave 2009 1080p x265", 5.0))

        assertThat(releases.of(movie, listOf(movieVideo), SavingsOptions()) {}!!.map { it.name }).containsExactly("Arapef 2009 1080p x265")
    }

    @Test
    fun `should not tell that there is nothing if the search is down`() {
        answers["Arapef 2009"] = SearchResult(emptyList(), couldSearch = false)

        assertThat(releases.of(movie, listOf(movieVideo), SavingsOptions()) {}).isNull()
    }

    @Test
    fun `should add a transfer which doesn't overwrite`() {
        val suggestion = Suggestion("Dobi S01 1080p x265", "magnet:?xt=urn:btih:" + "a".repeat(40), 4_000_000_000, 8_000_000_000, 1080, 40, listOf(1, 2), isPack = true)
        val record = SavingsRecord("series-tvdb-1-S1", "{tvdb-1}", "Dobi", null, 1, "f", 1, "", "k", 1080, listOf(suggestion))
        every { search.refreshCacheStateAndStats(any()) } answers { firstArg() }
        every { commands.addQueuedTorrentToTransfer(any(), any(), any(), any(), any()) } returns QueuedTorrentResult.Added(hit("a", 1.0), "Premiumize")

        assertThat(releases.download(record, suggestion)).isTrue
        verify {
            commands.addQueuedTorrentToTransfer(
                match { it.single().name == suggestion.name && it.single().magnetUri == suggestion.uri }, "{tvdb-1}", MediaType.Series, 1,
                QualityUpgrade(1080, listOf(1, 2), isSmaller = true),
            )
        }

        every { commands.addQueuedTorrentToTransfer(any(), any(), any(), any(), any()) } returns QueuedTorrentResult.NothingDownloadable
        assertThat(releases.download(record, suggestion)).isFalse
    }

    @Test
    fun `should take a pack without some of the episodes instead of single episodes`() {
        val three = listOf(video(1), video(2), video(3))
        val entry = season.copy(videos = three.map { it.video })
        fun pack(vararg held: Int) = hit("Dobi S01 1080p x265", 2.0 * held.size).copy(fileNames = held.map { "Dobi.S01E0$it.mkv" })
        finds("Dobi S01", pack(1, 2))
        finds("Dobi S01E03", hit("Dobi S01E03 1080p x265", 2.0))

        assertThat(releases.of(entry, three, SavingsOptions()) {}!!.single().episodes).containsExactly(1, 2)
        assertThat(searched).containsExactly("Dobi S01")

        // less than half of them
        finds("Dobi S01", pack(1))
        assertThat(releases.of(entry, three, SavingsOptions()) {}!!.single().episodes).containsExactly(3)
    }
}
