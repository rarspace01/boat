package boat.savings

import boat.library.CloudFileService.RemoteFile
import boat.rename.LibraryVideoProbes
import boat.rename.ProbeResult
import boat.releases.QualityLevel
import boat.rename.VideoInfo
import boat.rename.VideoProbe
import boat.savings.SmallerVersionsService.State
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue

internal class SmallerVersionsServiceTest {
    @TempDir
    lateinit var library: File

    private class MemoryStore : SavingsStore {
        val records = linkedMapOf<String, SavingsRecord>()
        override fun all() = records.values.toList()
        override fun find(id: String) = records[id]
        override fun save(record: SavingsRecord) { records[record.id] = record }
        override fun delete(ids: Collection<String>) { records.keys.removeAll(ids.toSet()) }
        private var options: SavingsOptions? = null
        override fun lastOptions() = options
        override fun saveLastOptions(options: SavingsOptions) { this.options = options }
    }

    private val store = MemoryStore()
    private val releases: SmallerReleases = mockk()
    private val files = mutableMapOf<String, Long>()
    private val heights = mutableMapOf<String, Int>()
    private val seconds = mutableMapOf<String, Double>()
    private val probed = ConcurrentLinkedQueue<String>()
    private val searched = mutableListOf<String>()
    private val runtimeIds = mutableListOf<String>()
    private val pauses = mutableListOf<Duration>()
    private var probeFails = false

    private val probes = object : LibraryVideoProbes {
        override fun forLibrary(libraryFolder: File) = VideoProbe { file ->
            probed += file.name
            val height = heights[file.name] ?: 1080
            if (probeFails) ProbeResult.Failed("gone")
            else ProbeResult.Read(VideoInfo(width = height * 16 / 9, height = height, codec = "h264", bitrate = 20_000_000, durationSeconds = seconds[file.name] ?: 6000.0))
        }

        override fun save() = Unit
    }

    private val service by lazy { newService() }

    private fun newService() =
        SmallerVersionsService(
            store, releases, { folder -> files.filterKeys { it.startsWith(File(folder).name + "/") }.map { (path, size) -> RemoteFile(path.substringAfter('/'), size) } },
            probes, { id, _, _ -> runtimeIds += id; 100.0 }, { 2 }, { it.run() }, { pauses += it },
        )

    private val suggestion = Suggestion("Arapef 2009 1080p x265", "magnet:?xt=urn:btih:" + "a".repeat(40), 5_000_000_000, 25_000_000_000, 1080, 40)

    @BeforeEach
    fun setUp() {
        File(library, "Movies").mkdir()
        File(library, "Series-Shows").mkdir()
        every { releases.of(any(), any(), any(), any()) } answers {
            lastArg<() -> Unit>()()
            searched += firstArg<LibraryEntry>().title
            listOf(suggestion)
        }
    }

    private fun movie(title: String, id: Int, gigabytes: Int): String {
        val name = "$title (2009) {tmdb-$id}.mkv"
        files["Movies/${title.first()}/$name"] = gigabytes * 1_000_000_000L
        return name
    }

    private fun run(options: SavingsOptions = SavingsOptions()): State {
        assertThat(service.start(library, options)).isTrue
        return service.state
    }

    @Test
    fun `should start with what can save the most and go on behind it in the next run`() {
        movie("Arapef", 1, 30)
        // larger, but so long that it can't become much smaller
        seconds[movie("Bogabo", 2, 32)] = 36_000.0
        movie("Dobi", 3, 20)

        val done = run(SavingsOptions(level = QualityLevel.BALANCED, searches = 1)) as State.Done

        assertThat(searched).containsExactly("Arapef")
        assertThat(done.searches).isEqualTo(1)
        assertThat(done.open).isEqualTo(2)
        assertThat(done.largestOpenBytes).isEqualTo(32_000_000_000)
        assertThat(service.found().single().title).isEqualTo("Arapef")

        assertThat((run(SavingsOptions(level = QualityLevel.BALANCED)) as State.Done).open).isZero
        assertThat(searched).containsExactly("Arapef", "Dobi", "Bogabo")
        assertThat(pauses).containsExactly(SmallerVersionsService.PAUSE_BETWEEN_SEARCHES)
        assertThat(runtimeIds).startsWith("tmdb-1")
    }

    @Test
    fun `should not read the whole library before the first search`() {
        (1..40).forEach { movie("Arapef$it", it, 30) }

        run(SavingsOptions(searches = 1))

        assertThat(probed).hasSizeLessThanOrEqualTo(SmallerVersionsService.READ_AHEAD + 1)
    }

    @Test
    fun `should not search what is too small already or below the resolution`() {
        movie("Arapef", 1, 3)
        heights[movie("Bogabo", 2, 30)] = 720

        run()

        assertThat(searched).isEmpty()
        assertThat(store.records.values.map { it.suggestions }).containsExactly(emptyList(), emptyList())
        probed.clear()
        run()
        assertThat(probed).isEmpty()
    }

    @Test
    fun `should check again with other options, for changed files and after a while`() {
        movie("Arapef", 1, 30)
        run()
        run()
        assertThat(searched).hasSize(1)

        run(SavingsOptions(level = QualityLevel.HIGH))
        assertThat(searched).hasSize(2)
        movie("Arapef", 1, 29)
        run(SavingsOptions(level = QualityLevel.HIGH))
        assertThat(searched).hasSize(3)
        store.records.replaceAll { _, record -> record.copy(checkedAt = Instant.now().minus(Duration.ofDays(31))) }
        run(SavingsOptions(level = QualityLevel.HIGH))
        assertThat(searched).hasSize(4)
    }

    @Test
    fun `should forget what is gone, but nothing it didn't look at`() {
        movie("Arapef", 1, 30)
        files["Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi - s01e01.mkv"] = 30_000_000_000
        run()
        assertThat(store.records.keys).containsExactlyInAnyOrder("movie-tmdb-1", "series-tvdb-1-S1")

        files.clear()
        run(SavingsOptions(series = false))

        assertThat(store.records.keys).containsExactly("series-tvdb-1-S1")
    }

    @Test
    fun `should not keep an outage as checked and stop after some`() {
        (1..5).forEach { movie("Arapef$it", it, 30) }
        every { releases.of(any(), any(), any(), any()) } returns null

        val done = run() as State.Done

        assertThat(store.records).isEmpty()
        assertThat(done.open).isEqualTo(5)
        assertThat(done.problem).contains("don't answer")
        verify(exactly = SmallerVersionsService.MAX_FAILED_SEARCHES) { releases.of(any(), any(), any(), any()) }
    }

    @Test
    fun `should not keep videos ffprobe gave no answer for as checked`() {
        (1..9).forEach { movie("Arapef$it", it, 30) }
        probeFails = true

        val done = run() as State.Done

        assertThat(store.records).isEmpty()
        assertThat(done.problem).contains("ffprobe")
        assertThat(probed).hasSize(SmallerVersionsService.MAX_UNREAD)
    }

    @Test
    fun `should remember what was downloaded`() {
        movie("Arapef", 1, 30)
        run()
        every { releases.download(any(), any()) } returnsMany listOf(false, true)

        assertThat(service.download("movie-tmdb-1", suggestion.key)).contains("nothing was added")
        assertThat(store.records.values.single().requested).isEmpty()
        assertThat(service.download("movie-tmdb-1", suggestion.key)).startsWith("Added")
        assertThat(store.records.values.single().requested).containsExactly(suggestion.key)
        assertThat(service.download("movie-tmdb-1", "other")).contains("isn't there any more")
    }

    @Test
    fun `should remember a download while the files change`() {
        movie("Arapef", 1, 30)
        run()
        every { releases.download(any(), any()) } returns true
        service.download("movie-tmdb-1", suggestion.key)

        // both versions are there, then the cleanup keeps the old one
        files["Movies/A/Arapef (2009) {tmdb-1}.dup1.mkv"] = 5_000_000_000
        run()
        assertThat(service.found()).isEmpty()
        files.remove("Movies/A/Arapef (2009) {tmdb-1}.dup1.mkv")
        run()

        assertThat(searched).hasSize(2)
        assertThat(service.found().single().openSuggestions()).isEmpty()
    }

    @Test
    fun `should not search what is hidden until it is shown again`() {
        movie("Arapef", 1, 30)
        run()
        assertThat(service.hide("movie-tmdb-1", true)).isTrue
        assertThat(service.hide("movie-tmdb-2", true)).isFalse
        movie("Arapef", 1, 29)

        run()
        assertThat(searched).hasSize(1)
        assertThat(service.found().single().hidden).isTrue

        service.hide("movie-tmdb-1", false)
        run()
        assertThat(searched).hasSize(2)
    }

    @Test
    fun `should start from the beginning after a reset, but keep what is hidden`() {
        movie("Arapef", 1, 30)
        movie("Bogabo", 2, 20)
        run()
        service.hide("movie-tmdb-2", true)

        assertThat(service.reset()).isTrue
        assertThat(service.state).isEqualTo(State.Idle)
        assertThat(store.records.keys).containsExactly("movie-tmdb-2")
        run()
        assertThat(searched).containsExactly("Arapef", "Bogabo", "Arapef")
    }

    @Test
    fun `should remember the options over a reset and a restart`() {
        assertThat(service.lastOptions).isEqualTo(SavingsOptions())
        val options = SavingsOptions(movies = false, minimumHeight = 720, level = QualityLevel.ANY, searches = 25)
        run(options)
        service.reset()

        assertThat(service.lastOptions).isEqualTo(options)
        assertThat(newService().lastOptions).isEqualTo(options)
    }

    @Test
    fun `should read the options from their key`() {
        QualityLevel.entries.forEach {
            val options = SavingsOptions(fromHeight = 2160, minimumHeight = 720, level = it, minimumSavingPercent = 50)
            assertThat(SavingsOptions.ofKey(options.key)).isEqualTo(options)
        }
        listOf("", "k", "1080-1080-GONE-30", "a-1080-SMALL-30").forEach { assertThat(SavingsOptions.ofKey(it)).isNull() }
    }

    @Test
    fun `should not reset while it runs`() {
        movie("Arapef", 1, 30)
        var whileRunning: Boolean? = null
        every { releases.of(any(), any(), any(), any()) } answers { whileRunning = service.reset(); listOf(suggestion) }

        run()

        assertThat(whileRunning).isFalse
        assertThat(service.found()).hasSize(1)
    }

    @Test
    fun `should only leave open what no download replaces`() {
        fun release(number: Int, vararg episodes: Int) =
            suggestion.copy(uri = "magnet:?xt=urn:btih:%040x".format(number), savedBytes = number * 1_000L, episodes = episodes.toList(), isPack = episodes.size > 1)
        val first = release(1, 1)
        val record = SavingsRecord("series-tvdb-1-S1", "{tvdb-1}", "Dobi", null, 1, "f", 1, "", "k", 1080, listOf(first, release(2, 1), release(3, 2)))

        assertThat(record.savedBytes).isEqualTo(5_000)
        val downloaded = record.copy(requested = listOf(first.key))
        assertThat(downloaded.openSuggestions()).containsExactly(release(3, 2))
        assertThat(downloaded.savedBytes).isEqualTo(3_000)

        val pack = release(4, 1, 2)
        assertThat(record.copy(suggestions = listOf(pack, release(5, 1, 2, 3)), requested = listOf(pack.key)).openSuggestions()).isEmpty()
    }
}
