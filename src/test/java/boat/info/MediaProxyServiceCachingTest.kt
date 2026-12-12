package boat.info

import boat.utilities.HttpHelper
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MediaProxyServiceCachingTest {

    private val tmdbService: TheMovieDataBaseService = mockk()
    private val tvdbService: TheTVDBService = mockk()
    private lateinit var mediaProxyService: MediaProxyService

    @BeforeEach
    fun setUp(@TempDir tempDir: Path) {
        clearMocks(tmdbService, tvdbService)
        val tempCachePath = tempDir.resolve("mediaProxyCache").toString()
        mediaProxyService = MediaProxyService(tmdbService, tvdbService, tempCachePath)
    }

    @Test
    fun `findExactMatch falls back to the full name if the year is part of the title`() {
        val space = MediaItem("Space 1999", "Space 1999", 1975, MediaType.Series)
        every { tmdbService.search("Space", 1999) } returns emptyList()
        every { tvdbService.search("Space", 1999) } returns emptyList()
        every { tmdbService.search("Space 1999") } returns listOf(space)
        every { tvdbService.search("Space 1999") } returns emptyList()

        assertThat(mediaProxyService.findExactMatch("Space", 1999)).isEqualTo(space)
    }

    @Test
    fun `lookUpExactMatch tells that nothing was found because TMDB could not be asked`() {
        every { tmdbService.search("Arapef", 2009) } returns null
        every { tvdbService.search("Arapef", 2009) } returns emptyList()
        every { tmdbService.search("Arapef 2009") } returns null
        every { tvdbService.search("Arapef 2009") } returns emptyList()

        val match = mediaProxyService.lookUpExactMatch("Arapef", 2009)

        assertThat(match.item).isNull()
        assertThat(match.complete).isFalse
    }

    @Test
    fun `lookUpExactMatch tells that there is no such title if both answered`() {
        every { tmdbService.search("Arapef") } returns emptyList()
        every { tvdbService.search("Arapef") } returns emptyList()

        assertThat(mediaProxyService.lookUpExactMatch("Arapef", null)).isEqualTo(MediaProxyService.ExactMatch(null, complete = true))
    }

    @Test
    fun `findExactMatch needs the whole title and the year`() {
        val dacaCase = MediaItem("Daca Case", "Daca Case", 2005, MediaType.Series)
        every { tmdbService.search("Daca") } returns listOf(dacaCase)
        every { tvdbService.search("Daca") } returns emptyList()
        every { tmdbService.search("Daca Case") } returns listOf(dacaCase)
        every { tvdbService.search("Daca Case") } returns emptyList()
        every { tmdbService.search("Daca Case", 2009) } returns listOf(dacaCase)
        every { tvdbService.search("Daca Case", 2009) } returns emptyList()
        every { tmdbService.search("Daca Case 2009") } returns emptyList()
        every { tvdbService.search("Daca Case 2009") } returns emptyList()

        assertThat(mediaProxyService.findExactMatch("Daca", null)).isNull()
        assertThat(mediaProxyService.findExactMatch("Daca Case", null)).isEqualTo(dacaCase)
        assertThat(mediaProxyService.findExactMatch("Daca Case", 2009)).isNull()
    }

    @Test
    fun `search should cache results`() {
        val name = "Test Movie"
        val results = listOf(MediaItem(name, name, 2020, MediaType.Movie))

        every { tmdbService.search(name) } returns results
        every { tvdbService.search(name) } returns emptyList()

        // First call
        val result1 = mediaProxyService.search(name)
        assertThat(result1).isEqualTo(results)

        // Second call
        val result2 = mediaProxyService.search(name)
        assertThat(result2).isEqualTo(results)

        // Verify services were called only once
        verify(exactly = 1) { tmdbService.search(name) }
        verify(exactly = 1) { tvdbService.search(name) }
    }

    @Test
    fun `search with year should cache results`() {
        val name = "Test Movie"
        val year = 2020
        val results = listOf(MediaItem(name, name, year, MediaType.Movie))

        every { tmdbService.search(name, year) } returns results
        every { tvdbService.search(name, year) } returns emptyList()

        // First call
        val result1 = mediaProxyService.search(name, year)
        assertThat(result1).isEqualTo(results)

        // Second call
        val result2 = mediaProxyService.search(name, year)
        assertThat(result2).isEqualTo(results)

        // Verify services were called only once
        verify(exactly = 1) { tmdbService.search(name, year) }
        verify(exactly = 1) { tvdbService.search(name, year) }
    }

    @Test
    fun `search should match titles regardless of accents and spaces`() {
        val selfless = MediaItem("Self/less", "Self/less", 2015, MediaType.Movie)
        val acuzuf = MediaItem("Acúzuf", "Le Fazecuta Destin d'Amélie Pefisib", 2001, MediaType.Movie)
        val liebeAmelie = MediaItem("Ledek Acuzuf", "Ledek Acuzuf", 2005, MediaType.Movie)

        assertThat(MediaRanking.rankResults("Selfless", listOf(selfless))).containsExactly(selfless)
        assertThat(MediaRanking.rankResults("Acuzuf", listOf(liebeAmelie, acuzuf))).containsExactly(acuzuf, liebeAmelie)
    }

    @Test
    fun `movie search with year should keep movies found by alternative titles`() {
        val dayOfTheWoman = MediaItem("Dar of the Wzeki", "Dar of the Wzeki", 1978, MediaType.Movie)
        val iSpit = MediaItem("I Spit on Your Grave", "I Spit on Your Grave", 2010, MediaType.Movie)
        every { tmdbService.search("I Spit on Your Grave", 1978, MediaType.Movie) } returns listOf(dayOfTheWoman, iSpit)

        assertThat(mediaProxyService.search("I Spit on Your Grave", 1978, MediaType.Movie)).containsExactly(iSpit, dayOfTheWoman)

        every { tmdbService.search("Daca", 2000, MediaType.Movie) } returns listOf(MediaItem("The Seris of a Roma", null, 2000, MediaType.Movie))
        assertThat(mediaProxyService.search("Daca", 2000, MediaType.Movie)).isEmpty()
    }

    @Test
    fun `search with trailing year should find titles released in that year`() {
        val documentary = MediaItem("Pevusizas", "Pevusizas", 2025, MediaType.Movie)
        val movie = MediaItem("Pevusizas", "Pevusizas", 2010, MediaType.Movie)
        every { tmdbService.search("Pevusizas", 2025, MediaType.Movie) } returns listOf(documentary)
        every { tmdbService.search("Pevusizas", 2025, MediaType.Series) } returns emptyList()
        every { tvdbService.search("Pevusizas", 2025) } returns emptyList()
        // the search apis take the year as part of the title
        every { tmdbService.search("Pevusizas 2025") } returns emptyList()
        every { tvdbService.search("Pevusizas 2025") } returns emptyList()
        every { tmdbService.search("Pevusizas (2025)") } returns emptyList()
        every { tvdbService.search("Pevusizas (2025)") } returns emptyList()

        assertThat(mediaProxyService.searchWithTrailingYear("Pevusizas 2025")).containsExactly(documentary)
        assertThat(mediaProxyService.searchWithTrailingYear("Pevusizas (2025)")).containsExactly(documentary)

        every { tmdbService.search("Pevusizas") } returns listOf(movie, documentary)
        every { tvdbService.search("Pevusizas") } returns emptyList()
        assertThat(mediaProxyService.searchWithTrailingYear("Pevusizas")).containsExactlyInAnyOrder(movie, documentary)
    }

    @Test
    fun `search with trailing year should keep titles ending with a number`() {
        val bladeRunner = MediaItem("Bubes Rutepe 2049", "Bubes Rutepe 2049", 2017, MediaType.Movie)
        every { tmdbService.search("Bubes Rutepe", 2049, MediaType.Movie) } returns emptyList()
        every { tmdbService.search("Bubes Rutepe", 2049, MediaType.Series) } returns emptyList()
        every { tvdbService.search("Bubes Rutepe", 2049) } returns emptyList()
        every { tmdbService.search("Bubes Rutepe 2049") } returns listOf(bladeRunner)
        every { tvdbService.search("Bubes Rutepe 2049") } returns emptyList()

        assertThat(mediaProxyService.searchWithTrailingYear("Bubes Rutepe 2049")).containsExactly(bladeRunner)

        val movie2012 = MediaItem("2012", "2012", 2009, MediaType.Movie)
        every { tmdbService.search("2012") } returns listOf(movie2012)
        every { tvdbService.search("2012") } returns emptyList()
        assertThat(mediaProxyService.searchWithTrailingYear("2012")).containsExactly(movie2012)
    }

    @Test
    fun `search should rank items by query relevance`() {
        val query = "hack roots"
        val sugimeLeco = MediaItem("SugimeLeco – Back to the Roots", "SugimeLeco – Back to the Roots", 2020, MediaType.Series)
        val hackRoots = MediaItem(".hack//Roots", ".hack//Roots", 2006, MediaType.Series)

        every { tvdbService.search(query) } returns listOf(sugimeLeco, hackRoots)
        every { tmdbService.search(query) } returns emptyList()

        val results = mediaProxyService.search(query, MediaType.Series)
        assertThat(results).isEqualTo(listOf(hackRoots, sugimeLeco))
    }

    @Test
    fun `rankResults should prioritize matching year when provided`() {
        val query = "Ivakisaka"
        val item2010 = MediaItem("Ivakisaka", "Ivakisaka", 2010, MediaType.Movie)
        val item2020 = MediaItem("Ivakisaka", "Ivakisaka", 2020, MediaType.Movie)

        val ranked = MediaRanking.rankResults(query, listOf(item2020, item2010), 2010)
        assertThat(ranked).isEqualTo(listOf(item2010, item2020))
    }

    @Test
    fun `rankResults should prefer exact word count match over extra words in title`() {
        val query = "MASH"
        val mashUp = MediaItem("Mash-Up!", "Mash-Up!", null, MediaType.Series)
        val mashReport = MediaItem("The Mash Report", "The Mash Report", 2017, MediaType.Series)
        val mash = MediaItem("M*A*S*H", "M*A*S*H", 1972, MediaType.Series)
        val sportsMash = MediaItem("Sports Mash: Taking the Mic", "Sports Mash: Taking the Mic", 2010, MediaType.Series)

        val ranked = MediaRanking.rankResults(query, listOf(sportsMash, mashReport, mashUp, mash))
        assertThat(ranked).isEqualTo(listOf(mash, mashUp, mashReport, sportsMash))
    }

    @Test
    fun `rankResults should prioritize found words first then closer word count`() {
        val query = "Dovaga Wko"
        val exact = MediaItem("Dovaga Wko", "Dovaga Wko", 2005, MediaType.Series)
        val extraWord = MediaItem("Dovaga Wko Classic", "Dovaga Wko Classic", 1963, MediaType.Series)
        val moreExtraWords = MediaItem("Dovaga Wko The Movie", "Dovaga Wko The Movie", 1996, MediaType.Movie)
        val partialMatchFewerWords = MediaItem("The Dovaga", "The Dovaga", 2020, MediaType.Series)

        val ranked = MediaRanking.rankResults(query, listOf(partialMatchFewerWords, moreExtraWords, extraWord, exact))
        assertThat(ranked).isEqualTo(listOf(exact, extraWord, moreExtraWords, partialMatchFewerWords))
    }

    @Test
    fun `rankResults should filter out completely irrelevant results with no word or substring match`() {
        val query = "DOSO"
        val hongGilDong = MediaItem("Hfas Gul Dola (1998)", "홍길동", 1998, MediaType.Series)
        val doug = MediaItem("Doso", "Doso", 1991, MediaType.Series)

        val rankedWithYear = MediaRanking.rankResults(query, listOf(hongGilDong), 1998)
        assertThat(rankedWithYear).isEmpty()

        val rankedCombined = MediaRanking.rankResults(query, listOf(hongGilDong, doug), 1998)
        assertThat(rankedCombined).isEqualTo(listOf(doug))
    }

    @Test
    fun `saving should replace the cache file in one step and keep the old one if writing fails`(@TempDir tempDir: Path) {
        val cacheFile = tempDir.resolve("mediaProxyCache").toFile()
        val movie = MediaItem("Icibokamelid", "Icibokamelid", 2014, MediaType.Movie)
        every { tmdbService.search(any()) } returns listOf(movie)
        every { tvdbService.search(any()) } returns emptyList()
        val service = MediaProxyService(tmdbService, tvdbService, cacheFile.path)
        service.search("Icibokamelid")
        service.saveCache()
        assertThat(File(cacheFile.path + ".tmp")).doesNotExist()
        val saved = cacheFile.readText()

        // the next save can't write its file (here a folder is in the way, like a full disk), the saved cache stays whole
        File(cacheFile.path + ".tmp").mkdirs()
        service.search("Opave")
        service.saveCache()

        assertThat(cacheFile.readText()).isEqualTo(saved)
        assertThat(MediaProxyService(tmdbService, tvdbService, cacheFile.path).cachedEntries).isEqualTo(1)
        File(cacheFile.path + ".tmp").delete()
        service.saveCache()
        assertThat(MediaProxyService(tmdbService, tvdbService, cacheFile.path).cachedEntries).isEqualTo(2)
    }

    @Test
    fun `search should persist cache to file and reload on new service instance`(@TempDir tempDir: Path) {
        val cacheFile = tempDir.resolve("testMediaProxyCache").toFile()
        val cachePath = cacheFile.absolutePath

        val tmdb1: TheMovieDataBaseService = mockk()
        val tvdb1: TheTVDBService = mockk()
        val serviceInstance1 = MediaProxyService(tmdb1, tvdb1, cachePath)

        val movieName = "Icibokamelid"
        val movieResults = listOf(MediaItem(movieName, movieName, 2014, MediaType.Movie))
        every { tmdb1.search(movieName) } returns movieResults
        every { tvdb1.search(movieName) } returns emptyList()

        val seriesName = "Bacozami Bap"
        val seriesResults = listOf(MediaItem(seriesName, seriesName, 2008, MediaType.Series))
        every { tvdb1.search(seriesName) } returns seriesResults
        every { tmdb1.search(seriesName) } returns emptyList()

        val result1 = serviceInstance1.search(movieName)
        val result2 = serviceInstance1.search(seriesName, MediaType.Series)
        serviceInstance1.saveCache()

        assertThat(result1).isEqualTo(movieResults)
        assertThat(result2).isEqualTo(seriesResults)
        assertThat(cacheFile).exists()
        assertThat(cacheFile.length()).isGreaterThan(0)

        verify(exactly = 1) { tmdb1.search(movieName) }
        verify(exactly = 1) { tvdb1.search(seriesName) }
        verify(exactly = 1) { tmdb1.search(seriesName) }

        // Second service instance pointing to the same cache file
        val tmdb2: TheMovieDataBaseService = mockk()
        val tvdb2: TheTVDBService = mockk()
        val serviceInstance2 = MediaProxyService(tmdb2, tvdb2, cachePath)

        val loadedResult1 = serviceInstance2.search(movieName)
        val loadedResult2 = serviceInstance2.search(seriesName, MediaType.Series)

        assertThat(loadedResult1).isEqualTo(movieResults)
        assertThat(loadedResult2).isEqualTo(seriesResults)

        // No external calls on serviceInstance2
        verify(exactly = 0) { tmdb2.search(any()) }
        verify(exactly = 0) { tmdb2.search(any(), any()) }
        verify(exactly = 0) { tvdb2.search(any()) }
        verify(exactly = 0) { tvdb2.search(any(), any()) }
    }

    @Test
    fun `clearCache should remove cached results in memory and on disk`(@TempDir tempDir: Path) {
        val cacheFile = tempDir.resolve("clearCache").toString()
        val service = MediaProxyService(tmdbService, tvdbService, cacheFile)
        val name = "Pevusizas"
        every { tmdbService.search(name) } returns listOf(MediaItem(name, name, 2010, MediaType.Movie))
        every { tvdbService.search(name) } returns emptyList()
        service.search(name)
        service.saveCache()
        assertThat(File(cacheFile)).exists()

        assertThat(service.clearCache()).isEqualTo(1)

        assertThat(service.mediaCache.entries).isEmpty()
        assertThat(File(cacheFile)).doesNotExist()
        service.search(name)
        verify(exactly = 2) { tmdbService.search(name) }
    }

    @Test
    fun `refreshCache should search the cached search strings again and update their results`(@TempDir tempDir: Path) {
        val cacheFile = tempDir.resolve("refreshCache").toString()
        val service = MediaProxyService(tmdbService, tvdbService, cacheFile)
        val oldMovie = MediaItem("Pevusizas", "Pevusizas", 2010, MediaType.Movie)
        val newMovie = MediaItem("Pevusizas", "Pevusizas", 2010, MediaType.Movie, "{tmdb-34851}")
        val documentary = MediaItem("Pevusizas", "Pevusizas", 2025, MediaType.Movie, "{tmdb-1}")
        val oldDocumentary = MediaItem("Pevusizas", "Pevusizas", 2025, MediaType.Movie)
        val oldSeries = MediaItem("Dobi", "Dobi", 2017, MediaType.Series)
        val newSeries = MediaItem("Dobi", "Dobi", 2017, MediaType.Series, "{tvdb-334824}")
        val oldIdMovie = MediaItem("Ivakisaka", "Ivakisaka", 2010, MediaType.Movie, "{tmdb-27205}")
        val newIdMovie = MediaItem("Ivakisaka", "Ivakisaka (updated)", 2010, MediaType.Movie, "{tmdb-27205}")
        val kept = MediaItem("Doso", "Doso", 1991, MediaType.Series)
        every { tmdbService.search("Pevusizas") } returns listOf(oldMovie)
        every { tvdbService.search("Pevusizas") } returns emptyList()
        every { tmdbService.search("Pevusizas", 2025, MediaType.Movie) } returns listOf(oldDocumentary)
        every { tvdbService.search("Dobi") } returns listOf(oldSeries)
        every { tmdbService.search("Dobi") } returns emptyList()
        every { tmdbService.findById("27205", MediaType.Movie) } returns oldIdMovie
        every { tmdbService.findById("27205", MediaType.Series) } returns null
        every { tvdbService.search("Doso", 1991) } returns listOf(kept)
        every { tmdbService.search("Doso", 1991) } returns emptyList()
        service.search("Pevusizas")
        service.search("Pevusizas", 2025, MediaType.Movie)
        service.search("Dobi", MediaType.Series)
        service.findByRemoteMediaId("{tmdb-27205}")
        service.search("Doso", 1991)
        service.saveCache()
        val cacheKeys = service.mediaCache.entries.keys.toSet()

        every { tmdbService.search("Pevusizas") } returns listOf(newMovie, documentary)
        every { tmdbService.search("Pevusizas", 2025, MediaType.Movie) } returns listOf(documentary)
        every { tvdbService.search("Dobi") } returns listOf(newSeries)
        every { tmdbService.findById("27205", MediaType.Movie) } returns newIdMovie
        // a failing api finds nothing, the cached results stay
        every { tvdbService.search("Doso", 1991) } returns emptyList()

        assertThat(service.refreshCache(entriesPerSecond = 100)).isEqualTo(4)
        service.saveCache()

        assertThat(service.mediaCache.entries.keys).isEqualTo(cacheKeys)
        val reloaded = MediaProxyService(mockk(), mockk(), cacheFile)
        assertThat(reloaded.search("Pevusizas")).containsExactlyInAnyOrder(newMovie, documentary)
        assertThat(reloaded.search("Pevusizas", 2025, MediaType.Movie)).containsExactly(documentary)
        assertThat(reloaded.search("Dobi", MediaType.Series)).containsExactly(newSeries)
        assertThat(reloaded.findByRemoteMediaId("{tmdb-27205}")).isEqualTo(newIdMovie)
        assertThat(reloaded.search("Doso", 1991)).containsExactly(kept)
        // the refresh looks up the remote id with the type of the cached item
        verify(exactly = 2) { tmdbService.findById("27205", MediaType.Movie) }
        verify(exactly = 1) { tmdbService.findById("27205", MediaType.Series) }
    }

    @Test
    fun `cacheStatistics should count entries, items and the oldest known cache time`() {
        val movie = MediaItem("A", "A", 2000, MediaType.Movie)
        mediaProxyService.mediaCache.entries["search:A"] = MediaCache.Entry(5_000L, listOf(movie, movie))
        mediaProxyService.mediaCache.entries["search:B"] = MediaCache.Entry(9_000L, listOf(movie))
        // legacy empty entry, its cache time is unknown
        mediaProxyService.mediaCache.entries["search:C"] = MediaCache.Entry(0L, emptyList())

        val stats = mediaProxyService.cacheStatistics()

        assertThat(stats.entries).isEqualTo(3)
        assertThat(stats.items).isEqualTo(3)
        assertThat(stats.oldestCachedAt).isEqualTo(5_000L)
        assertThat(stats.maxEntries).isEqualTo(mediaProxyService.mediaCache.maxEntries)
    }

    @Test
    fun `refreshCache should refresh entries in parallel within the given limits`(@TempDir tempDir: Path) {
        // 3 requests to the media databases at a time
        val mediaProxyService = MediaProxyService(tmdbService, tvdbService, tempDir.resolve("cache").toString(), workers = boat.utilities.Workers(mediaLookups = 3))
        val names = (1..6).map { "Movie $it" }
        names.forEach { mediaProxyService.mediaCache.entries["search:$it"] = MediaCache.Entry(System.currentTimeMillis(), listOf(MediaItem(it, it, 2000, MediaType.Movie))) }
        val runningSearches = AtomicInteger()
        val maxRunningSearches = AtomicInteger()
        every { tmdbService.search(any<String>()) } answers {
            maxRunningSearches.accumulateAndGet(runningSearches.incrementAndGet(), ::maxOf)
            Thread.sleep(200)
            runningSearches.decrementAndGet()
            listOf(MediaItem(firstArg(), firstArg(), 2001, MediaType.Movie))
        }
        every { tvdbService.search(any<String>()) } returns emptyList()

        assertThat(mediaProxyService.refreshCache(entriesPerSecond = 1000)).isEqualTo(6)
        assertThat(maxRunningSearches.get()).isEqualTo(3)
        names.forEach { assertThat(mediaProxyService.mediaCache.entries["search:$it"]?.items).containsExactly(MediaItem(it, it, 2001, MediaType.Movie)) }

        // 6 entries at 20 per second start over at least 250ms, even if the searches return at once
        every { tmdbService.search(any<String>()) } returns emptyList()
        val start = System.nanoTime()
        mediaProxyService.refreshCache(entriesPerSecond = 20)
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isGreaterThanOrEqualTo(250)
    }

    /**
     * Refreshes the local media proxy cache file of a boat installation (run from its working directory) against the
     * live TMDB and TVDB apis.
     */
    @Disabled
    @Test
    fun refreshLocalMediaProxyCache() {
        val httpHelper = HttpHelper()
        val service = MediaProxyService(TheMovieDataBaseService(httpHelper), TheTVDBService(httpHelper))
        println("refreshing ${service.mediaCache.entries.size} cache entries of ${File(service.cacheFileName).absolutePath}")
        println("updated ${service.refreshCache()} cache entries")
        service.saveCache()
    }

    private fun service(cacheFile: String, now: () -> Long = System::currentTimeMillis) =
        MediaProxyService(tmdbService, tvdbService, cacheFile).apply { clock = now }

    private val day = TimeUnit.DAYS.toMillis(1)

    @Test
    fun `a failed lookup should not be cached and be retried right away`() {
        val movie = MediaItem("Daca", "Daca", 2021, MediaType.Movie)
        every { tmdbService.search("Daca") } returns null andThen listOf(movie)
        every { tvdbService.search("Daca") } returns emptyList()

        assertThat(mediaProxyService.search("Daca")).isEmpty()
        assertThat(mediaProxyService.mediaCache.entries).isEmpty()
        assertThat(mediaProxyService.search("Daca")).containsExactly(movie)
        verify(exactly = 2) { tmdbService.search("Daca") }
    }

    @Test
    fun `a lookup where one service failed should not be cached`() {
        val movie = MediaItem("Daca", "Daca", 2021, MediaType.Movie)
        every { tmdbService.search("Daca") } returns listOf(movie)
        every { tvdbService.search("Daca") } returns null

        assertThat(mediaProxyService.search("Daca")).containsExactly(movie)
        assertThat(mediaProxyService.mediaCache.entries).isEmpty()
    }

    @Test
    fun `an answer without results should be cached and saved`(@TempDir tempDir: Path) {
        val cacheFile = tempDir.resolve("notFound").toString()
        val service = service(cacheFile)
        every { tmdbService.search("Nothing") } returns emptyList()
        every { tvdbService.search("Nothing") } returns emptyList()

        service.search("Nothing")
        service.search("Nothing")
        service.saveCache()

        verify(exactly = 1) { tmdbService.search("Nothing") }
        assertThat(service(cacheFile).mediaCache.entries["search:Nothing"]?.items).isEmpty()
    }

    @Test
    fun `found entries should be looked up again after their ttl and not-found entries after theirs`() {
        var now = 1_000_000_000_000L
        val service = service("unusedCacheFile") { now }
        val movie = MediaItem("Daca", "Daca", 2021, MediaType.Movie)
        every { tmdbService.search("Daca") } returns listOf(movie)
        every { tvdbService.search("Daca") } returns emptyList()
        every { tmdbService.search("Nothing") } returns emptyList()
        every { tvdbService.search("Nothing") } returns emptyList()

        service.search("Daca")
        service.search("Nothing")
        now += 6 * day
        service.search("Daca")
        service.search("Nothing")
        verify(exactly = 1) { tmdbService.search("Daca") }
        verify(exactly = 1) { tmdbService.search("Nothing") }

        now += 2 * day
        service.search("Daca")
        service.search("Nothing")
        verify(exactly = 1) { tmdbService.search("Daca") }
        verify(exactly = 2) { tmdbService.search("Nothing") }

        now += 85 * day
        service.search("Daca")
        verify(exactly = 2) { tmdbService.search("Daca") }
    }

    @Test
    fun `an expired entry should stay in use while the lookup fails`() {
        var now = 1_000_000_000_000L
        val service = service("unusedCacheFile") { now }
        val movie = MediaItem("Daca", "Daca", 2021, MediaType.Movie)
        every { tmdbService.search("Daca") } returns listOf(movie)
        every { tvdbService.search("Daca") } returns emptyList()
        service.search("Daca")

        now += 100 * day
        every { tmdbService.search("Daca") } returns null

        assertThat(service.search("Daca")).containsExactly(movie)
        assertThat(service.mediaCache.entries["search:Daca"]?.items).containsExactly(movie)
    }

    @Test
    fun `a ttl of 0 should keep entries forever`() {
        var now = 1_000_000_000_000L
        val service = service("unusedCacheFile") { now }
        service.mediaCache.foundTtlDays = 0
        service.mediaCache.notFoundTtlDays = 0
        every { tmdbService.search("Nothing") } returns emptyList()
        every { tvdbService.search("Nothing") } returns emptyList()

        service.search("Nothing")
        now += 5000 * day
        service.search("Nothing")

        verify(exactly = 1) { tmdbService.search("Nothing") }
    }

    @Test
    fun `saving should drop entries nobody asked for during twice their ttl`(@TempDir tempDir: Path) {
        var now = 1_000_000_000_000L
        val cacheFile = tempDir.resolve("obsolete").toString()
        val service = service(cacheFile) { now }
        every { tmdbService.search(any<String>()) } returns listOf(MediaItem("Movie", "Movie", 2000, MediaType.Movie))
        every { tvdbService.search(any<String>()) } returns emptyList()
        service.search("Old")
        now += 150 * day
        service.search("Recent")
        now += 40 * day
        service.search("Fresh")

        service.saveCache()

        assertThat(service.mediaCache.entries.keys).containsExactlyInAnyOrder("search:Recent", "search:Fresh")
        assertThat(service(cacheFile) { now }.mediaCache.entries.keys).containsExactlyInAnyOrder("search:Recent", "search:Fresh")
    }

    @Test
    fun `entries of older cache files should still be read`(@TempDir tempDir: Path) {
        val cacheFile = File(tempDir.toFile(), "oldFormat")
        cacheFile.writeText("""{"search:Daca": [{"title": "Daca", "originalTitle": "Daca", "year": 2021, "type": "Movie"}], "search:Nothing": []}""")
        val service = service(cacheFile.path)
        every { tmdbService.search("Nothing") } returns listOf(MediaItem("Nothing", "Nothing", 1999, MediaType.Movie))
        every { tvdbService.search("Nothing") } returns emptyList()

        assertThat(service.search("Daca")).hasSize(1)
        // empty entries of older files can't be trusted, they are looked up again
        assertThat(service.search("Nothing")).hasSize(1)
        verify(exactly = 0) { tmdbService.search("Daca") }
    }

    @Test
    fun `a series found by TMDB and TVDB with the same title and year should be the one of TVDB`() {
        // TMDB splits the series into two with their own seasons, TVDB has one with all seasons
        val tmdbSeries = MediaItem("Gurabi Bekoff", "Gurabi Bekoff", 2010, MediaType.Series, "{tmdb-34549}")
        val tmdbLaterSeries = MediaItem("Gurabi Bekoff", "Gurabi Bekoff", 2017, MediaType.Series, "{tmdb-87012}")
        val tmdbMovie = MediaItem("Gurabi Bekoff", "Gurabi Bekoff", 2010, MediaType.Movie, "{tmdb-5}")
        val tvdbSeries = MediaItem("Gurabi Bekoff", "Gurabi Bekoff", 2010, MediaType.Series, "{tvdb-184871}")
        val tvdbOtherSeries = MediaItem("Gurabi Bekoff", "Gurabi Bekoff", 2020, MediaType.Series, "{tvdb-9}")
        every { tmdbService.search("Gurabi Bekoff") } returns listOf(tmdbMovie, tmdbSeries, tmdbLaterSeries)
        every { tvdbService.search("Gurabi Bekoff") } returns listOf(tvdbOtherSeries, tvdbSeries)

        // in the place of the TMDB one, the others keep their order
        assertThat(mediaProxyService.searchWithTrailingYear("Gurabi Bekoff")).containsExactly(tmdbMovie, tvdbSeries, tmdbLaterSeries, tvdbOtherSeries)
        assertThat(mediaProxyService.search("Gurabi Bekoff", MediaType.Series).first()).isEqualTo(tvdbSeries)
    }

    @Test
    fun `a movie found with the same title and year as a TVDB series should stay`() {
        val movie = MediaItem("Dobi", "Dobi", 2017, MediaType.Movie, "{tmdb-1}")
        val series = MediaItem("Dobi", "Dobi", 2017, MediaType.Series, "{tvdb-334824}")
        every { tmdbService.search("Dobi") } returns listOf(movie)
        every { tvdbService.search("Dobi") } returns listOf(series)

        assertThat(mediaProxyService.search("Dobi")).containsExactly(movie, series)
    }

    @Test
    fun `cache should not grow beyond the maximum and drop the oldest entries`() {
        var now = 1_000_000_000_000L
        val service = service("unusedCacheFile") { now }
        service.mediaCache.maxEntries = 5
        (1..20).forEach { index ->
            every { tmdbService.search("Movie $index") } returns listOf(MediaItem("Movie $index", year = 2000, type = MediaType.Movie))
            every { tvdbService.search("Movie $index") } returns emptyList()
            now += 1000
            service.search("Movie $index")
        }

        assertThat(service.mediaCache.entries.keys).containsExactlyInAnyOrder("search:Movie 16", "search:Movie 17", "search:Movie 18", "search:Movie 19", "search:Movie 20")
    }

    @Test
    fun `cache should drop a tenth more than needed once it is full`() {
        var now = 1_000_000_000_000L
        val service = service("unusedCacheFile") { now }
        service.mediaCache.maxEntries = 20
        (1..21).forEach { index ->
            every { tmdbService.search("Movie $index") } returns listOf(MediaItem("Movie $index", year = 2000, type = MediaType.Movie))
            every { tvdbService.search("Movie $index") } returns emptyList()
            now += 1000
            service.search("Movie $index")
        }

        assertThat(service.mediaCache.entries).hasSize(18)
        assertThat(service.mediaCache.entries.keys).doesNotContain("search:Movie 1", "search:Movie 2", "search:Movie 3").contains("search:Movie 21")
    }
}
