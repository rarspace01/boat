package boat.subtitles

import boat.core.HttpHelper
import boat.hoster.TestHosters
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executor

internal class SubtitleLookupServiceTest {

    @TempDir
    lateinit var base: File

    private val match = """{"data":[{"attributes":{"language":"en","moviehash_match":true,"files":[{"file_id":7}]}}]}"""
    private val none = """{"data":[]}"""

    /** The answers of OpenSubtitles in turn, the last one again and again. */
    private var answers = listOf(HttpHelper.PageResponse(200, match))
    private val asked = mutableListOf<String>()
    private var now = Instant.parse("2026-12-20T12:00:00Z")

    private val openSubtitles = OpenSubtitles({ "key" }, { url, _ ->
        asked += url
        answers.getOrElse(asked.size - 1) { answers.last() }
    }, TestHosters.noRateLimit("opensubtitles-test"), {})

    private val cache = SubtitleLookupCache(null)

    // runs right away instead of on a thread of its own, the hash is the name of the file
    private fun service(hash: (File) -> String? = { it.nameWithoutExtension }, executor: Executor = Executor { it.run() }) =
        SubtitleLookupService(openSubtitles, cache, executor, { now }, hash)

    private fun video(path: String) = File(base, path).apply { parentFile.mkdirs(); writeText("x") }.let { path }

    private fun done(service: SubtitleLookupService) = service.state as SubtitleLookupService.State.Done

    @Test
    fun `should look the videos up and only ask again for what changed or after a while`() {
        val first = video("Series-Shows/D/Dobi/e01.mkv")
        val second = video("Series-Shows/D/Dobi/e02.mkv")
        val service = service()

        assertThat(service.lookup(base, listOf(first, second, "Series-Shows/D/Dobi/gone.mkv"), listOf("en"))).isTrue()

        assertThat(asked).hasSize(2).allMatch { "moviehash_match=only" in it }
        assertThat(done(service).done).isEqualTo(3)
        assertThat(service.result(first, 1)?.matches?.map { it.fileId }).containsExactly(7L)

        service.lookup(base, listOf(first, second), listOf("en"))
        assertThat(asked).hasSize(2)
        assertThat(done(service).fromCache).isEqualTo(2)

        // another language, and a month later
        service.lookup(base, listOf(first), listOf("de"))
        now = now.plus(Duration.ofDays(31))
        service.lookup(base, listOf(second), listOf("en"))
        assertThat(asked).hasSize(4)
    }

    @Test
    fun `should not ask for a file which can't be hashed`() {
        val small = video("Movies/A/small.mkv")
        val service = service(hash = { null })

        service.lookup(base, listOf(small), listOf("en"))

        assertThat(asked).isEmpty()
        assertThat(service.result(small, 1)?.hash).isNull()
    }

    @Test
    fun `should go on after OpenSubtitles asked to slow down once`() {
        answers = listOf(HttpHelper.PageResponse(429, "", retryAfterSeconds = 3), HttpHelper.PageResponse(200, none))
        val service = service()

        service.lookup(base, listOf(video("Series-Shows/D/Dobi/e01.mkv"), video("Series-Shows/D/Dobi/e02.mkv")), listOf("en"))

        assertThat(asked).hasSize(3)
        assertThat(done(service).problem).isNull()
    }

    @Test
    fun `should stop when OpenSubtitles keeps refusing and keep what was found`() {
        answers = listOf(HttpHelper.PageResponse(200, match), HttpHelper.PageResponse(429, ""))
        val videos = listOf(video("Series-Shows/D/Dobi/e01.mkv"), video("Series-Shows/D/Dobi/e02.mkv"), video("Series-Shows/D/Dobi/e03.mkv"))
        val service = service()

        service.lookup(base, videos, listOf("en"))

        assertThat(done(service).problem).contains("refused more requests")
        assertThat(service.result(videos[0], 1)).isNotNull()
        assertThat(service.result(videos[1], 1)).isNull()
    }

    @Test
    fun `should stop at a refused key and keep what was found`() {
        answers = listOf(HttpHelper.PageResponse(200, match), HttpHelper.PageResponse(401, ""))
        val videos = listOf(video("Series-Shows/D/Dobi/e01.mkv"), video("Series-Shows/D/Dobi/e02.mkv"), video("Series-Shows/D/Dobi/e03.mkv"))
        val service = service()

        service.lookup(base, videos, listOf("en"))

        assertThat(asked).hasSize(2)
        assertThat(done(service).problem).contains("refused the api key", "OPENSUBTITLES_APIKEY")
        assertThat(service.result(videos[0], 1)).isNotNull()
    }

    @Test
    fun `should give up when OpenSubtitles doesn't answer again and again, without keeping the failures`() {
        answers = listOf(HttpHelper.PageResponse(0, ""))
        val videos = (1..12).map { video("Series-Shows/D/Dobi/e$it.mkv") }
        val service = service()

        service.lookup(base, videos, listOf("en"))

        assertThat(asked).hasSize(10)
        assertThat(done(service).failed).isEqualTo(10)
        assertThat(done(service).problem).contains("didn't answer 10 times")
        assertThat(service.result(videos[0], 1)).isNull()
    }

    @Test
    fun `should not start twice and stop when asked`() {
        val waiting = mutableListOf<Runnable>()
        val videos = listOf(video("Series-Shows/D/Dobi/e01.mkv"), video("Series-Shows/D/Dobi/e02.mkv"))
        val service = service(executor = { waiting += it })

        assertThat(service.lookup(base, videos, listOf("en"))).isTrue()
        assertThat(service.lookup(base, videos, listOf("en"))).isFalse()
        assertThat(service.stop()).isTrue()
        waiting.single().run()

        assertThat(asked).isEmpty()
        assertThat(done(service).stopped).isTrue()
        assertThat(service.lookup(base, emptyList(), listOf("en"))).isFalse()
    }
}
