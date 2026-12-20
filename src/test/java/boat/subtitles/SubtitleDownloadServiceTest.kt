package boat.subtitles

import boat.core.HttpHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executor

internal class SubtitleDownloadServiceTest {

    @TempDir
    lateinit var base: File

    private val library get() = File(base, "library")
    private var now = Instant.parse("2026-12-20T12:00:00Z")
    private val reset = Instant.parse("2026-12-21T06:00:00Z")

    private val loginAnswer = HttpHelper.PageResponse(200, """{"user":{"allowed_downloads":1000,"vip":true},"base_url":"vip-api.opensubtitles.com","token":"t"}""")
    private fun link(remaining: Int) = HttpHelper.PageResponse(200,
        """{"link":"https://www.opensubtitles.com/download/x","file_name":"x.srt","remaining":$remaining,"reset_time_utc":"$reset"}""")

    /** The answers to the downloads in turn (the last one again and again), a login always works. */
    private var downloadAnswers = listOf(link(997))
    private var downloadsAsked = 0
    private var fileAnswer: HttpHelper.BinaryResponse? = HttpHelper.BinaryResponse(200, "subtitle".toByteArray())

    private val transport = FakeOpenSubtitlesTransport({ request ->
        if (request.url.endsWith("/login")) loginAnswer else downloadAnswers.getOrElse(downloadsAsked++) { downloadAnswers.last() }
    }, { fileAnswer })

    private val lookupCache = SubtitleLookupCache(null)
    private val openSubtitles = FakeOpenSubtitlesTransport.client(transport, clock = { now })
    private val lookups = SubtitleLookupService(openSubtitles, lookupCache, { it.run() }, { now }, { null })
    private val queueFile get() = File(base, "cache/${SubtitleDownloadQueue.FILE_NAME}")

    // runs right away instead of on a thread of its own
    private fun service(executor: Executor = Executor { it.run() }) =
        SubtitleDownloadService(openSubtitles, lookups, SubtitleDownloadQueue(queueFile), { library }, executor, { now })

    private fun match(language: String, fileId: Long, hearingImpaired: Boolean = false, forced: Boolean = false, downloads: Int = 1) =
        SubtitleMatch(language, null, hearingImpaired, forced, downloads, hashMatch = true, fileId = fileId, feature = null)

    /** A video below the library which was looked up with [matches]. */
    private fun video(path: String, vararg matches: SubtitleMatch): String {
        val file = File(library, path).apply { parentFile.mkdirs(); writeText("video") }
        lookupCache.put(path, SubtitleLookupCache.Lookup(file.length(), file.lastModified(), "hash", listOf("en", "de"), now.toEpochMilli(), matches.toList()))
        return path
    }

    private fun episode(number: Int) = video("Series-Shows/D/Dobi/Dobi.S01E0$number.mkv", match("en", number.toLong()))

    private fun downloadedIds() = transport.sent.filter { it.url.endsWith("/download") }.map { it.body }

    @Test
    fun `should download the best hash match next to the video`() {
        val path = video("Series-Shows/D/Dobi/Dobi.S01E01.mkv",
            match("en", 1, hearingImpaired = true, downloads = 900), match("en", 2, downloads = 10), match("en", 3, forced = true, downloads = 5000),
            match("de", 4))
        val service = service()

        assertThat(service.enqueue(listOf(path), listOf("en", "de"))).isEqualTo(2)

        // no sounds written out before downloaded most, never forced
        assertThat(downloadedIds()).containsExactly("""{"file_id":2}""", """{"file_id":4}""")
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E01.en.srt").readText()).isEqualTo("subtitle")
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E01.de.srt")).exists()
        assertThat(service.downloaded(path).map { it.fileName }).containsExactly("Dobi.S01E01.en.srt", "Dobi.S01E01.de.srt")
        assertThat(service.queued).isZero()
        assertThat(service.remainingToday).isEqualTo(997)
        assertThat(transport.sent.count { it.url.endsWith("/login") }).isEqualTo(1)
    }

    @Test
    fun `should not replace a subtitle which is there and not queue a video without a hash match`() {
        val path = episode(1)
        File(library, "Series-Shows/D/Dobi/Dobi.S01E01.en.srt").writeText("mine")
        val notLookedUp = "Series-Shows/D/Dobi/Dobi.S01E02.mkv".also { File(library, it).writeText("video") }
        val service = service()

        assertThat(service.enqueue(listOf(path, notLookedUp), listOf("en"))).isEqualTo(1)

        assertThat(downloadedIds()).isEmpty()
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E01.en.srt").readText()).isEqualTo("mine")
        assertThat(service.queued).isZero()
    }

    @Test
    fun `should wait for the next day when the downloads of today are used up and go on by itself, also after a restart`() {
        downloadAnswers = listOf(link(1), link(0))
        val episodes = (1..4).map(::episode)

        service().enqueue(episodes, listOf("en"))

        // two downloaded, the second said none are left
        assertThat(downloadedIds()).hasSize(2)
        val restarted = service()
        assertThat(restarted.queued).isEqualTo(2)
        assertThat(restarted.resumeAt).isEqualTo(reset.plus(Duration.ofMinutes(1)))

        restarted.resumeWhenDue()
        assertThat(downloadedIds()).hasSize(2)

        now = reset.plus(Duration.ofMinutes(2))
        downloadAnswers = listOf(link(999))
        downloadsAsked = 0
        restarted.resumeWhenDue()

        assertThat(downloadedIds()).hasSize(4)
        assertThat(restarted.queued).isZero()
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E04.en.srt")).exists()
    }

    @Test
    fun `should wait until the reset it saw last when OpenSubtitles refuses for the limit, else an hour`() {
        downloadAnswers = listOf(link(5), HttpHelper.PageResponse(406, ""))
        val service = service()

        service.enqueue((1..3).map(::episode), listOf("en"))

        assertThat(service.queued).isEqualTo(2)
        assertThat(service.resumeAt).isEqualTo(reset.plus(Duration.ofMinutes(1)))

        val fresh = SubtitleDownloadService(openSubtitles, lookups, SubtitleDownloadQueue(null), { library }, { it.run() }, { now })
        downloadsAsked = 1
        fresh.enqueue(listOf(episode(5)), listOf("en"))
        assertThat(fresh.resumeAt).isEqualTo(now.plus(Duration.ofHours(1)))
    }

    @Test
    fun `should log in again once when the session is gone`() {
        downloadAnswers = listOf(HttpHelper.PageResponse(401, ""), link(10))
        val service = service()

        service.enqueue(listOf(episode(1)), listOf("en"))

        assertThat(transport.sent.count { it.url.endsWith("/login") }).isEqualTo(2)
        assertThat(service.queued).isZero()
    }

    @Test
    fun `should stop until it is started again when the login is refused`() {
        val refusing = FakeOpenSubtitlesTransport({ HttpHelper.PageResponse(401, "") })
        val client = FakeOpenSubtitlesTransport.client(refusing)
        val service = SubtitleDownloadService(client, lookups, SubtitleDownloadQueue(null), { library }, { it.run() }, { now })

        service.enqueue(listOf(episode(1)), listOf("en"))

        assertThat(service.isPaused).isTrue()
        assertThat(service.problem).contains("refused the login")
        service.resumeWhenDue()
        assertThat(refusing.sent).hasSize(1)
    }

    @Test
    fun `should drop a subtitle which is gone and put one which fails behind the others`() {
        downloadAnswers = listOf(HttpHelper.PageResponse(410, ""), HttpHelper.PageResponse(500, ""), link(10))
        val service = service()

        service.enqueue((1..3).map(::episode), listOf("en"))

        // 1 gone, 2 failed and went behind 3, then 3 and 2 were downloaded
        assertThat(downloadedIds()).containsExactly("""{"file_id":1}""", """{"file_id":2}""", """{"file_id":3}""", """{"file_id":2}""")
        assertThat(service.queued).isZero()
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E01.en.srt")).doesNotExist()
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E02.en.srt")).exists()
    }

    @Test
    fun `should not ask again for a download which was counted when only the file failed`() {
        fileAnswer = null
        val service = service()

        service.enqueue(listOf(episode(1)), listOf("en"))

        // the file is fetched three times, the download (which counts) is asked for once, then a break
        assertThat(downloadedIds()).hasSize(1)
        assertThat(transport.fetched).hasSize(3)
        assertThat(service.problem).contains("couldn't be fetched")
        assertThat(service.queued).isEqualTo(1)
        assertThat(service.resumeAt).isEqualTo(now.plus(Duration.ofHours(1)))
    }

    @Test
    fun `should keep the queue when stopped and go on when asked`() {
        val waiting = mutableListOf<Runnable>()
        val service = service(executor = { waiting += it })
        service.enqueue((1..2).map(::episode), listOf("en"))

        service.pause()
        waiting.removeAt(0).run()
        service.resumeWhenDue()

        assertThat(downloadedIds()).isEmpty()
        assertThat(service.queued).isEqualTo(2)
        assertThat(waiting).isEmpty()

        service.resume()
        waiting.removeAt(0).run()
        assertThat(service.queued).isZero()
    }
}
