package boat.app

import boat.jobs.DownloadMonitor
import boat.library.LibraryIndex
import boat.media.MediaProxyService
import boat.releases.TorrentType
import boat.transfer.TransferService
import boat.web.SearchController
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.annotation.DirtiesContext
import java.io.File
import java.time.Duration

/** A file of a Mediathek from the search to the library with its subtitles, the services are the real ones (see [DownloadFlowTest]). */
@DirtiesContext
internal class MediathekFlowTest : BoatSpringTest() {
    @Autowired
    lateinit var searchController: SearchController

    @Autowired
    lateinit var downloadMonitor: DownloadMonitor

    @Autowired
    lateinit var transferService: TransferService

    @Autowired
    lateinit var mediaProxyService: MediaProxyService

    @Autowired
    lateinit var libraryIndex: LibraryIndex

    private val video = "https://nrodlzdf-a.akamaihd.net/a_6660k_p37v17.mp4"
    private val subtitle = "https://utstreaming.zdf.de/a.xml"

    @Test
    fun shouldBringAMovieWithItsSubtitlesToTheDrive() {
        hosterGateway.transfersTtl = Duration.ZERO
        mediaProxyService.clearCache()
        libraryIndex.letterFolders(TorrentType.entries).forEach(libraryIndex::forget)
        web.on("api.themoviedb.org/3/movie/8?") { """{"id":8,"title":"The Osugol","original_title":"The Osugol","release_date":"2020-05-01","original_language":"en"}""" }
        web.on("mediathekviewweb.de/api/query") {
            """{"err":null,"result":{"results":[{"channel":"ZDF","topic":"Movies","title":"The Osugol","description":"","timestamp":1700000000,"duration":5400,
                "size":1000000,"url_subtitle":"$subtitle","url_video":"$video","url_video_hd":"","id":"1"}]}}"""
        }
        web.on(subtitle) { """<tt xmlns="http://www.w3.org/ns/ttml"><body><p begin="00:00:01.000" end="00:00:02.000">Schön</p></body></tt>""" }

        val page = searchController.queryPage(null, null, null, "The Osugol 2020", "{tmdb-8}", "Movie", null)
        assertThat(page).contains("German, dubbed", "trusted", "Mediathek", "action=\"./mediathek\"", video, "1080p")

        val answer = searchController.downloadFromMediathek(video, "The Osugol", "{tmdb-8}", "Movie", 2020, null, subtitle, 1000000, "de")
        assertThat(answer.statusCode.value()).isEqualTo(303)

        upload()

        val files = rclone.drive.walkTopDown().filter { it.isFile }.associate { it.relativeTo(rclone.drive).path to it.readText() }
        assertThat(files.keys.map { File(it).extension }).containsExactlyInAnyOrder("mp4", "srt")
        assertThat(files.entries.single { it.key.endsWith(".mp4") }.value).isEqualTo(video)
        val srt = files.entries.single { it.key.endsWith(".srt") }
        assertThat(srt.value).contains("Schön")
        assertThat(files.keys.single { it.endsWith(".mp4") }).isEqualTo("Movies/O/The Osugol (2020) {tmdb-8}.1080p.dub-de.mp4")
        // next to the video, named like it
        assertThat(srt.key).isEqualTo(files.keys.single { it.endsWith(".mp4") }.removeSuffix(".mp4") + ".de.srt")
        assertThat(web.requestsTo("premiumize.me/api/transfer/create")).isEmpty()
    }

    @Test
    fun shouldBringAnEpisodeOfUnknownSizeWithItsSubtitlesToTheDrive() {
        hosterGateway.transfersTtl = Duration.ZERO
        web.on("api.themoviedb.org/3/tv/9?") { """{"id":9,"name":"Kolu Pabi","original_name":"Kolu Pabi","first_air_date":"2001-05-01"}""" }
        web.on(subtitle) { """<tt xmlns="http://www.w3.org/ns/ttml"><body><p begin="00:00:01.000" end="00:00:02.000">Ja</p></body></tt>""" }

        searchController.downloadFromMediathek(video, "Kolu Pabi", "{tmdb-9}", "Series", 2001, "S01E110", subtitle)
        upload()

        val files = rclone.drive.walkTopDown().filter { it.isFile }.map { it.name }.toList()
        assertThat(files).hasSize(2).allMatch { it.contains("S01E110") }
        assertThat(files.map { File(it).extension }).containsExactlyInAnyOrder("mp4", "srt")
    }

    /** Runs the job until every transfer is uploaded. */
    private fun upload() {
        val end = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (transferService.getAll().isNotEmpty()) {
            check(System.nanoTime() < end) { "not uploaded: ${transferService.getAll()}" }
            downloadMonitor.addTransfersToDownloadQueueAndUpdateTransferStatus()
            Thread.sleep(200)
        }
    }

    @Test
    fun shouldRefuseOtherFilesAndASeriesWithoutAnEpisode() {
        fun status(uri: String, type: String, episode: String?) =
            searchController.downloadFromMediathek(uri, "Kolu", "{tvdb-1}", type, null, episode).statusCode.value()

        assertThat(status("https://evil.example/a.mp4", "Movie", null)).isEqualTo(400)
        assertThat(status(video, "Series", null)).isEqualTo(400)
        assertThat(transferService.getAll()).isEmpty()
    }
}
