package boat.rename

import boat.core.Workers
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** A test run identifies its files at the same time, what it does with them goes in their order like before. */
internal class ContentRenamerParallelTest {

    @TempDir
    lateinit var library: File

    private val workers = Workers(renameFiles = 4)
    private val running = AtomicInteger()
    private val mostAtOnce = AtomicInteger()
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)

    @AfterEach
    fun close() = workers.close()

    private fun file(path: String) = File(library, path).apply {
        parentFile.mkdirs()
        writeText(path)
    }

    /** Each lookup takes 30 ms, the shows are found by the first word of their name. */
    private fun slowLookups() {
        val lookUp = { name: String? ->
            val now = running.incrementAndGet()
            mostAtOnce.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            Thread.sleep(30)
            running.decrementAndGet()
            val show = name.orEmpty().substringBefore(' ')
            listOf(MediaItem(show, year = 2001, type = MediaType.Series, id = "{tvdb-${show.length}}"))
        }
        every { mediaProxyService.search(any(), any<MediaType>()) } answers { lookUp(firstArg()) }
        every { mediaProxyService.search(any(), any<Int>(), any()) } answers { lookUp(firstArg()) }
    }

    private fun library() {
        (1..12).forEach { episode -> file("Series-Shows/K/Kolu.S01/Kolu.S01E%02d.mkv".format(episode)) }
        (1..12).forEach { episode -> file("Series-Shows/B/Bapetu.S01/Bapetu.S01E%02d.mkv".format(episode)) }
        // two releases of the same episode: the first in the order of the run keeps the name, the second is marked, and a
        // subtitle of one of them
        file("Series-Shows/B/Bapetu.S01.Other/Bapetu.S01E01.mkv")
        file("Series-Shows/B/Bapetu.S01.Other/Bapetu.S01E01.en.srt")
    }

    private fun run(renamer: ContentRenamer, isTestRun: Boolean = true) =
        renamer.processFilesFromDirectory(File(library, "Series-Shows").path, isTestRun = isTestRun, basePath = library.path)

    @Test
    fun shouldIdentifyTheFilesOfATestRunAtTheSameTime() {
        slowLookups()
        library()

        val start = System.nanoTime()
        val result = run(ContentRenamer(mediaProxyService, workers = workers))
        val millis = (System.nanoTime() - start) / 1_000_000

        assertThat(result.filesChecked).isEqualTo(26)
        assertThat(mostAtOnce.get()).isEqualTo(4)
        // one after the other 26 files would take 780 ms
        assertThat(millis).isLessThan(600)
    }

    @Test
    fun shouldMoveTheSameAsOneFileAfterTheOther() {
        slowLookups()
        library()

        val parallel = run(ContentRenamer(mediaProxyService, workers = workers))
        val sequential = run(ContentRenamer(mediaProxyService, workers = Workers(renameFiles = 1)))

        fun names(moves: List<ContentRenamer.Move>) = moves.map { it.source.name to it.target.path.removePrefix(library.path) }
        assertThat(names(parallel.moves)).isEqualTo(names(sequential.moves)).hasSize(26)
        assertThat(names(parallel.collisions)).isEqualTo(names(sequential.collisions))
        // the subtitle follows its video, the one which kept the plain name or the marked one
        assertThat(parallel.moves.map { it.target.name }).contains("Bapetu.S01E01.mkv", "Bapetu.S01E01.dup1.mkv", "Bapetu.S01E01.en.srt")
    }

    @Test
    fun shouldIdentifyTheFilesOfARealRunOneAfterTheOther() {
        slowLookups()
        library()

        val result = run(ContentRenamer(mediaProxyService, workers = workers), isTestRun = false)

        assertThat(result.moves).hasSize(26)
        assertThat(mostAtOnce.get()).isEqualTo(1)
    }

    @Test
    fun shouldTellTheErrorOfAFileOfATestRun() {
        every { mediaProxyService.search(any(), any<MediaType>()) } throws IllegalStateException("lookup failed")
        every { mediaProxyService.search(any(), any<Int>(), any()) } throws IllegalStateException("lookup failed")
        library()

        val error = runCatching { run(ContentRenamer(mediaProxyService, workers = workers)) }.exceptionOrNull()

        assertThat(error).isInstanceOf(IllegalStateException::class.java).hasMessage("lookup failed")
    }
}
