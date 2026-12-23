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
    private val queueStore = InMemorySubtitleDownloadStore()
    private val rejected = mutableListOf<Pair<String, String>>()
    private val transcribed = mutableSetOf<Pair<String, String>>()

    /** ffsubsync is a stand-in which logs this score, null: it isn't installed. */
    private var syncScore: Double? = null
    private val sync: SubtitleSync
        get() = syncScore?.let { score -> SubtitleSync(fakeFfsubsync(base, ffsubsyncLog(650.0, score)), 1) { 100.0 } }
            ?: SubtitleSync(File(base, "no-ffsubsync").path, 1) { 100.0 }

    // runs right away instead of on a thread of its own
    private val bsPlayer = FakeSubtitleProvider("bsplayer")
    private val subDl = FakeSubtitleProvider("subdl")
    private val providers = OtherSubtitleProviders(listOf(bsPlayer, subDl))

    private fun service(executor: Executor = Executor { it.run() }, client: OpenSubtitles = openSubtitles) =
        SubtitleDownloadService(client, lookups, SubtitleDownloadQueue(queueStore), { library }, executor, { now }, sync, { 0.3 }, providers, { path, language -> rejected += path to language },
            { path, language -> path to language in transcribed })

    private val srt = "1\n00:00:01,000 --> 00:00:04,000\nHello\n\n2\n00:01:36,500 --> 00:01:40,000\nWorld\n"

    private fun byId(language: String, fileId: Long, release: String, downloads: Int = 1) =
        SubtitleMatch(language, release, false, false, downloads, hashMatch = false, fileId = fileId, feature = null)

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
    fun `should not queue the language in which a video is being transcribed`() {
        val path = video("Series-Shows/D/Dobi/Dobi.S01E01.mkv", match("en", 1), match("de", 2))
        transcribed += path to "en"
        val service = service()

        assertThat(service.enqueue(listOf(path), listOf("en", "de"))).isEqualTo(1)
        assertThat(service.downloaded(path).map { it.language }).containsExactly("de")

        // once the transcription is over without a subtitle it can be downloaded
        transcribed.clear()
        assertThat(service.enqueue(listOf(path), listOf("en", "de"))).isEqualTo(1)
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

        val fresh = SubtitleDownloadService(openSubtitles, lookups, SubtitleDownloadQueue(InMemorySubtitleDownloadStore()), { library }, { it.run() }, { now })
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
        val service = SubtitleDownloadService(client, lookups, SubtitleDownloadQueue(InMemorySubtitleDownloadStore()), { library }, { it.run() }, { now })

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
    fun `should sync the release most like the video of the languages without a hash match and keep it when it fits`() {
        syncScore = 9000.0
        fileAnswer = HttpHelper.BinaryResponse(200, srt.toByteArray())
        val path = video("Series-Shows/D/Dobi/Dobi.S01E01.1080p.WEB.h264-GRP.mkv", match("en", 1),
            byId("de", 2, "Dobi.S01E01.720p.HDTV-OTHER", downloads = 5000), byId("de", 3, "Dobi.S01E01.1080p.WEB.h264-GRP"))
        val service = service()

        assertThat(service.enqueue(listOf(path), listOf("en", "de"), byId = true)).isEqualTo(2)

        assertThat(downloadedIds()).containsExactly("""{"file_id":1}""", """{"file_id":3}""")
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E01.1080p.WEB.h264-GRP.de.srt").readText()).isEqualTo(srt)
        val (hash, synced) = service.downloaded(path)
        assertThat(hash.fit).isNull()
        assertThat(synced.fit).isBetween(0.5, 0.7)
        assertThat(synced.rejected).isNull()
    }

    @Test
    fun `should not keep a synced subtitle which doesn't fit and not download it again`() {
        syncScore = 0.0
        fileAnswer = HttpHelper.BinaryResponse(200, srt.toByteArray())
        val path = video("Series-Shows/D/Dobi/Dobi.S01E01.mkv", byId("en", 2, "Dobi.S01E01.WEB"))
        val service = service()

        service.enqueue(listOf(path), listOf("en"), byId = true)
        assertThat(service.enqueue(listOf(path), listOf("en"), byId = true)).isZero()

        assertThat(downloadedIds()).hasSize(1)
        assertThat(File(library, "Series-Shows/D/Dobi").list()).containsExactly("Dobi.S01E01.mkv")
        assertThat(service.downloaded(path).single().rejected).isEqualTo("fits only 0 % after syncing")
        assertThat(service.rejectedCount).isEqualTo(1)
        assertThat(rejected).containsExactly(path to "en")
        assertThat(service.rejectedLanguages()).isEqualTo(mapOf(path to listOf("en")))
        assertThat(service.downloadedCount).isZero()
    }

    @Test
    fun `should only queue the subtitles found by id when asked and ffsubsync is there`() {
        val path = video("Series-Shows/D/Dobi/Dobi.S01E01.mkv", byId("en", 2, "Dobi.S01E01.WEB"))

        assertThat(service().enqueue(listOf(path), listOf("en"))).isZero()
        assertThat(service().enqueue(listOf(path), listOf("en"), byId = true)).isZero()
        assertThat(downloadedIds()).isEmpty()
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

    @Test
    fun `should fetch the subtitles of another provider without a login and go on with them past the daily limit`() {
        downloadAnswers = listOf(link(0))
        val fromOpenSubtitles = (1..2).map(::episode)
        val fromBsPlayer = (3..4).map { video("Series-Shows/D/Dobi/Dobi.S01E0$it.mkv", bsPlayer.match("en", "$it", hashMatch = true)) }
        val service = service()

        assertThat(service.enqueue(fromOpenSubtitles + fromBsPlayer, listOf("en"))).isEqualTo(4)

        // the first used up the downloads of today, the second waits, those of BSPlayer don't
        assertThat(downloadedIds()).hasSize(1)
        assertThat(bsPlayer.fetched).containsExactly("https://bsplayer/3", "https://bsplayer/4")
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E04.en.srt").readText()).contains("Hello")
        assertThat(service.queued).isEqualTo(1)
        assertThat(service.resumeAt).isEqualTo(reset.plus(Duration.ofMinutes(1)))
        assertThat(service.isPaused).isFalse()
    }

    @Test
    fun `should download from the other providers without an account of OpenSubtitles`() {
        val noAccount = FakeOpenSubtitlesTransport.client(transport, credentials = null, clock = { now })
        val path = video("Series-Shows/D/Dobi/Dobi.S01E01.mkv", match("en", 1, downloads = 900), bsPlayer.match("de", "1", hashMatch = true))
        val service = service(client = noAccount)

        assertThat(service.canDownload).isTrue()
        assertThat(service.canDownloadFromOpenSubtitles).isFalse()
        // the one of OpenSubtitles isn't queued, it couldn't be downloaded
        assertThat(service.enqueue(listOf(path), listOf("en", "de"))).isEqualTo(1)

        assertThat(transport.sent).isEmpty()
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E01.de.srt")).exists()
        assertThat(service.problem).isNull()
    }

    @Test
    fun `should drop a subtitle which is gone and try one which fails again later`() {
        val gone = video("Series-Shows/D/Dobi/Dobi.S01E01.mkv", bsPlayer.match("en", "gone", hashMatch = true))
        val failing = video("Series-Shows/D/Dobi/Dobi.S01E02.mkv", bsPlayer.match("en", "failing", hashMatch = true))
        bsPlayer.files = { url -> if (url.endsWith("gone")) Fetched.Gone else Fetched.Failed("down") }
        val service = service()

        service.enqueue(listOf(gone, failing), listOf("en"))

        assertThat(service.queued).isEqualTo(1)
        assertThat(service.problem).contains("bsplayer failed 10 times in a row")
        assertThat(service.resumeAt).isEqualTo(now.plus(Duration.ofHours(1)))
    }

    @Test
    fun `should sync a subtitle of another provider found by id`() {
        syncScore = 9000.0
        val path = video("Series-Shows/D/Dobi/Dobi.S01E01.mkv", bsPlayer.match("en", "1", hashMatch = false, release = "WEB"))
        bsPlayer.files = { Fetched.File(srt.toByteArray(), "x.srt") }
        val service = service()

        assertThat(service.enqueue(listOf(path), listOf("en"), byId = true)).isEqualTo(1)

        assertThat(service.downloaded(path).single().fit).isNotNull()
        assertThat(File(library, "Series-Shows/D/Dobi/Dobi.S01E01.en.srt")).exists()
    }

    @Test
    fun `should fetch the subtitles of another provider queued while OpenSubtitles waits for the next day`() {
        downloadAnswers = listOf(link(0))
        val service = service()
        service.enqueue((1..2).map(::episode), listOf("en"))
        assertThat(service.resumeAt).isEqualTo(reset.plus(Duration.ofMinutes(1)))

        val other = video("Series-Shows/D/Dobi/Dobi.S01E03.mkv", bsPlayer.match("en", "3", hashMatch = true))
        assertThat(service.enqueue(listOf(other), listOf("en"))).isEqualTo(1)

        assertThat(bsPlayer.fetched).containsExactly("https://bsplayer/3")
        // OpenSubtitles wasn't asked again and still waits
        assertThat(downloadedIds()).hasSize(1)
        assertThat(service.queued).isEqualTo(1)
        assertThat(service.resumeAt).isEqualTo(reset.plus(Duration.ofMinutes(1)))
        service.resumeWhenDue()
        assertThat(downloadedIds()).hasSize(1)
    }

    @Test
    fun `should not fetch the subtitles of another provider during a break after failures`() {
        downloadAnswers = listOf(HttpHelper.PageResponse(500, ""))
        val service = service()
        service.enqueue(listOf(episode(1)), listOf("en"))
        assertThat(service.problem).contains("OpenSubtitles failed 10 times in a row")

        service.enqueue(listOf(video("Series-Shows/D/Dobi/Dobi.S01E03.mkv", bsPlayer.match("en", "3", hashMatch = true))), listOf("en"))

        assertThat(bsPlayer.fetched).isEmpty()
    }

    @Test
    fun `should leave the subtitles of a provider at its daily limit for an hour and go on with the others`() {
        subDl.files = { Fetched.LimitReached("daily limit") }
        val limited = (1..2).map { video("Series-Shows/D/Dobi/Dobi.S01E0$it.mkv", subDl.match("en", "$it", hashMatch = true)) }
        val other = video("Series-Shows/D/Dobi/Dobi.S01E03.mkv", bsPlayer.match("en", "3", hashMatch = true))
        val service = service()

        service.enqueue(limited + other, listOf("en"))

        assertThat(subDl.fetched).hasSize(1)
        assertThat(bsPlayer.fetched).hasSize(1)
        assertThat(service.queued).isEqualTo(2)
        assertThat(service.problem).isEqualTo("daily limit")
        assertThat(service.resumeAt).isEqualTo(now.plus(Duration.ofHours(1)))
        assertThat(service.isPaused).isFalse()
    }

    @Test
    fun `should go on with the mkv an avi became with its first subtitle`() {
        val path = video("Movies/Kebi/Kebi.avi", match("en", 1), match("de", 2))
        val mkv = File(library, "Movies/Kebi/Kebi.mkv")
        val service = SubtitleDownloadService(openSubtitles, lookups, SubtitleDownloadQueue(queueStore), { library }, { it.run() }, { now }, sync, { 0.3 }, providers,
            onWritten = { video, _, language -> if (language == "en") File(library, video).renameTo(mkv) })

        assertThat(service.enqueue(listOf(path), listOf("en", "de"))).isEqualTo(2)

        assertThat(File(library, "Movies/Kebi/Kebi.de.srt")).exists()
        assertThat(service.queued).isZero()
        assertThat(service.downloaded("Movies/Kebi/Kebi.mkv").map { it.language }).containsExactly("de")
        assertThat(queueStore.records().filter { it.queuedAt != null }).isEmpty()
    }
}
