package boat.reencode

import boat.core.InMemoryCacheStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

internal class ReencodeAnalysisServiceTest {

    @TempDir
    lateinit var base: File

    private val probed = CopyOnWriteArrayList<String>()
    private val streams = MediaStreams("h264", 1920, 1080, 8_000_000, emptyList(), 2700.0, subtitles = emptyList())

    private fun probe(file: File): StreamProbeResult {
        probed += file.name
        return if ("broken" in file.name) StreamProbeResult.Unreadable("Invalid data") else StreamProbeResult.Read(streams)
    }

    private val store = InMemoryCacheStore<ProbeCache.Entry>()

    // runs the analysis right away instead of on a thread of its own
    private fun service(cache: ProbeCache = ProbeCache(store)) = ReencodeAnalysisService(::probe, { 2 }, cache, Executor { it.run() })

    private fun file(path: String, content: String = "x") = File(base, "library/$path").apply { parentFile.mkdirs(); writeText(content) }

    private fun library() = File(base, "library")

    private fun analysed(service: ReencodeAnalysisService) = service.state as ReencodeAnalysisService.State.Analysed

    @Test
    fun `should read the videos of the series and only with the movies asked for the movies`() {
        file("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv")
        file("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.en.srt")
        file("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E02.broken.mkv")
        file("Movies/A/Arapef (2009) {tmdb-5}.mkv")
        val service = service()

        assertThat(service.analyse(library(), includeMovies = false)).isTrue()

        val result = analysed(service)
        assertThat(result.files.map { it.relativePath }).containsExactly(
            "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv", "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E02.broken.mkv",
        )
        assertThat(result.files[0].streams).isEqualTo(streams)
        assertThat(result.files[1].streams).isNull()
        assertThat(result.files[1].problem).isEqualTo("Invalid data")
        assertThat(result.stopped).isFalse()
        assertThat(result.subtitleFiles).containsExactly("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.en.srt")
        // an unreadable file is read once more
        assertThat(probed).containsExactlyInAnyOrder("Dobi.S01E01.mkv", "Dobi.S01E02.broken.mkv", "Dobi.S01E02.broken.mkv")

        service.analyse(library(), includeMovies = true)

        assertThat(analysed(service).files.map { it.relativePath }).contains("Movies/A/Arapef (2009) {tmdb-5}.mkv")
    }

    @Test
    fun `should read only the movies and keep what is known of the series`() {
        file("Series-Shows/D/Dobi/Dobi.S01E01.mkv")
        file("Movies/A/Arapef (2009) {tmdb-5}.mkv")
        val service = service()
        service.analyse(library(), includeMovies = false)
        probed.clear()

        service.analyse(library(), includeMovies = true, includeSeries = false)

        assertThat(analysed(service).files.map { it.relativePath }).containsExactly("Movies/A/Arapef (2009) {tmdb-5}.mkv")
        assertThat(analysed(service).scopeText).isEqualTo("only the movies")
        service.analyse(library(), includeMovies = true)
        assertThat(probed).containsExactly("Arapef (2009) {tmdb-5}.mkv")
    }

    @Test
    fun `should only read the files again which changed, also after a restart`() {
        file("Series-Shows/D/Dobi/Dobi.S01E01.mkv")
        file("Series-Shows/D/Dobi/Dobi.S01E02.mkv")
        service().analyse(library(), includeMovies = false)
        probed.clear()
        file("Series-Shows/D/Dobi/Dobi.S01E02.mkv", "replaced by a larger file")
        file("Series-Shows/D/Dobi/Dobi.S01E03.mkv")

        // a new cache from the same file, like after a restart
        val service = service()
        service.analyse(library(), includeMovies = false)

        assertThat(probed).containsExactlyInAnyOrder("Dobi.S01E02.mkv", "Dobi.S01E03.mkv")
        assertThat(analysed(service).fromCache).isEqualTo(1)
        assertThat(analysed(service).files).hasSize(3)
    }

    @Test
    fun `should read a file again whose subtitle tracks were not kept, once`() {
        val cache = ProbeCache(store)
        val video = file("Series-Shows/D/Dobi/Dobi.S01E01.mkv")
        // kept before the subtitles were read
        cache.put("Series-Shows/D/Dobi/Dobi.S01E01.mkv", video.length(), video.lastModified(), streams.copy(subtitles = null))

        service(cache).analyse(library(), includeMovies = false)
        service(cache).analyse(library(), includeMovies = false)

        assertThat(probed).containsExactly("Dobi.S01E01.mkv")
        assertThat(cache.get("Series-Shows/D/Dobi/Dobi.S01E01.mkv", video.length(), video.lastModified())?.subtitles).isEmpty()
    }

    @Test
    fun `should forget the files which are gone`() {
        val cache = ProbeCache(store)
        file("Series-Shows/D/Dobi/Dobi.S01E01.mkv")
        val gone = file("Series-Shows/D/Dobi/Dobi.S01E02.mkv")
        service(cache).analyse(library(), includeMovies = false)
        assertThat(cache.size).isEqualTo(2)

        gone.delete()
        service(cache).analyse(library(), includeMovies = false)

        assertThat(cache.size).isEqualTo(1)
    }

    @Test
    fun `should keep what was read when it is stopped`() {
        file("Series-Shows/D/Dobi/Dobi.S01E01.mkv")
        file("Series-Shows/D/Dobi/Dobi.S01E02.mkv")
        lateinit var service: ReencodeAnalysisService
        // stopped while the first file is read
        service = ReencodeAnalysisService({ file -> service.stop(); probe(file) }, { 1 }, ProbeCache(null), Executor { it.run() })

        service.analyse(library(), includeMovies = false)

        val result = analysed(service)
        assertThat(result.stopped).isTrue()
        assertThat(result.files).hasSize(1)
    }

    @Test
    fun `should fail without a series folder`() {
        library().mkdirs()
        val service = service()

        service.analyse(library(), includeMovies = false)

        assertThat((service.state as ReencodeAnalysisService.State.Failed).message).contains("no Series-Shows folder")
    }

    @Test
    fun `should not start twice`() {
        file("Series-Shows/D/Dobi/Dobi.S01E01.mkv")
        val waiting = mutableListOf<Runnable>()
        val service = ReencodeAnalysisService(::probe, { 1 }, ProbeCache(null), Executor { waiting += it })

        assertThat(service.analyse(library(), includeMovies = false)).isTrue()
        assertThat(service.analyse(library(), includeMovies = false)).isFalse()
        assertThat(service.state).isInstanceOf(ReencodeAnalysisService.State.Running::class.java)

        waiting.single().run()
        assertThat(analysed(service).files).hasSize(1)
        assertThat(service.stop()).isFalse()
    }
}
