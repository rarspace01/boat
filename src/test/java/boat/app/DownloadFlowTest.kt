package boat.app

import boat.library.LibraryIndex
import boat.torrent.TorrentType
import boat.services.DownloadMonitor
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaType
import boat.info.QueueService
import boat.model.TransferStatus
import boat.multifileHoster.MultifileHosterService
import boat.services.TransferService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.cache.CacheManager
import org.springframework.test.annotation.DirtiesContext
import java.io.File
import java.time.Duration

/** How the library names a movie: title, year and TMDB id, the quality of the release. */
private const val UPLOADED_PATH = "Movies/O/The Osugol (2020) {tmdb-8}.1080p.x264.mkv"

/**
 * A title of the queue on its way to the drive, through the real services: the queue is searched, the best torrent goes
 * to the hoster, which downloads it, and once it is finished its file is uploaded with rclone. Only the internet
 * ([FakeWeb]: a search engine and the hoster) and rclone ([FakeRclone]) are replaced. The scheduled jobs are called
 * one after the other, as the scheduler would; they are `@Async`, so each step waits for what its job does.
 */
// the services keep what they saw (the transfers at the hoster, the checked folders), the other tests get a fresh start
@DirtiesContext
internal class DownloadFlowTest : BoatSpringTest() {

    @Autowired
    lateinit var downloadMonitor: DownloadMonitor

    @Autowired
    lateinit var queueService: QueueService

    @Autowired
    lateinit var transferService: TransferService

    @Autowired
    lateinit var mediaProxyService: MediaProxyService

    @Autowired
    lateinit var cacheManager: CacheManager

    @Autowired
    lateinit var multifileHosterService: MultifileHosterService

    @Autowired
    lateinit var libraryIndex: LibraryIndex

    private val hash = "0123456789abcdef0123456789abcdef01234567"
    private val releaseName = "The.Osugol.2020.1080p.BluRay.x264-GRP"
    private val fileLink = "https://dl.hoster.example/files/$releaseName.mkv"

    /** What the hoster says about the torrent: nothing before it was added, then its status. */
    @Volatile
    private var hosterStatus: String? = null

    @BeforeEach
    fun setUp() {
        // the hoster is asked every time instead of after 10 s, the context isn't used after this class
        multifileHosterService.remoteTorrentsCacheNanos = 0
        mediaProxyService.clearCache()
        cacheManager.cacheNames.forEach { cacheManager.getCache(it)?.clear() }
        libraryIndex.letterFolders(TorrentType.entries).forEach(libraryIndex::forget)
        searchEngineFinds(releaseName)
        hoster()
        // the movie of the queue entry
        web.on("api.themoviedb.org/3/movie/8?") { """{"id":8,"title":"The Osugol","original_title":"The Osugol","release_date":"2020-05-01"}""" }
    }

    private fun searchEngineFinds(name: String) {
        web.on("apibay.org/q.php") {
            """[{"name":"$name","info_hash":"${hash.uppercase()}","seeders":"50","leechers":"5","status":"vip","size":"2147483648"}]"""
        }
    }

    private fun hoster() {
        val api = "www.premiumize.me/api"
        web.on("$api/account/info") { """{"status":"success","limit_used":0.1}""" }
        web.on("www.premiumize.me/account?") { "<html><body></body></html>" }
        web.on("$api/cache/check") { request ->
            val items = request.url.split("items%5B%5D=").size - 1
            """{"status":"success","response":[${List(items) { "false" }.joinToString(",")}]}"""
        }
        web.on("$api/transfer/list") {
            val transfers = hosterStatus?.let { status ->
                """{"id":"remote-1","name":"$releaseName","status":"$status","message":"","progress":${if (status == "finished") 1 else 0.5},
                    "src":"magnet:?xt=urn:btih:$hash","folder_id":"folder-1","file_id":null}"""
            }.orEmpty()
            """{"status":"success","transfers":[$transfers]}"""
        }
        web.on("$api/transfer/create") {
            hosterStatus = "running"
            """{"status":"success","id":"remote-1","name":"$releaseName","type":"torrent"}"""
        }
        web.on("$api/folder/list?id=folder-1") {
            """{"status":"success","content":[{"id":"file-1","name":"$releaseName.mkv","type":"file","size":2000000000,"link":"$fileLink"}]}"""
        }
        web.on("$api/transfer/delete") {
            hosterStatus = null
            """{"status":"success"}"""
        }
    }

    /**
     * Runs the `@Async` [job] until [condition] holds. A job which is still running skips the next call, it is called
     * again until it gets its turn.
     */
    private fun runUntil(what: String, job: () -> Unit, condition: () -> Boolean) {
        val end = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        job()
        var calls = 1
        while (!condition()) {
            check(System.nanoTime() < end) { "timed out waiting for $what after $calls calls" }
            Thread.sleep(100)
            if (calls < 10 || calls % 10 == 0) job()
            calls++
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) = runUntil(what, {}, condition)

    @Test
    fun shouldBringAQueuedMovieToTheDrive() {
        queueService.add(MediaItem("The Osugol", year = 2020, type = MediaType.Movie, id = "{tmdb-8}"))

        // the queue: searched, the torrent goes to the hoster with the most traffic
        runUntil("the queue entry to be searched", downloadMonitor::checkForQueueEntries) { queueService.getQueue().isEmpty() }
        val added = transferService.getAll().single()
        // the title of TMDB in front of the release
        assertThat(added.name).isEqualTo("The Osugol | $releaseName")
        assertThat(added.source).isEqualTo("Premiumize")
        assertThat(added.remoteMediaId).isEqualTo("{tmdb-8}")
        assertThat(added.transferStatus).isEqualTo(TransferStatus.ADDED)

        // the hoster gets it and downloads it
        runUntil("the hoster to download it", downloadMonitor::addTransfersToDownloadQueueAndUpdateTransferStatus) {
            transferService.getAll().single().transferStatus == TransferStatus.DOWNLOADING_TO_MULTIHOSTER
        }
        assertThat(web.requestsTo("transfer/create")).hasSize(1)
        assertThat(web.requestsTo("transfer/create").single().url.lowercase()).contains("src=magnet%3a%3fxt%3durn%3abtih%3a$hash")
        val downloading = transferService.getAll().single()
        assertThat(downloading.remoteId).isEqualTo("remote-1")
        assertThat(downloading.transferStatus).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)

        // finished at the hoster: uploaded to the drive right away, then the torrent and the transfer are done
        hosterStatus = "finished"
        runUntil("the upload", downloadMonitor::addTransfersToDownloadQueueAndUpdateTransferStatus) {
            transferService.getAll().isEmpty()
        }
        val uploaded = rclone.drive.walkTopDown().filter { it.isFile }.map { it.relativeTo(rclone.drive).path }.toList()
        assertThat(uploaded).containsExactly(UPLOADED_PATH)
        assertThat(File(rclone.drive, UPLOADED_PATH).readText()).isEqualTo(fileLink)
        assertThat(rclone.calls.filter { it.contains("copyurl") }).singleElement().asString().contains(fileLink)
        assertThat(web.requestsTo("transfer/delete")).hasSize(1)
        assertThat(web.requestsTo("transfer/delete").single().url).contains("id=remote-1")
    }

    @Test
    fun shouldSkipAMovieWhichIsAlreadyInTheLibrary() {
        File(rclone.drive, "Movies/A/Another Osugol (2021) {tmdb-9}.mkv").apply { parentFile.mkdirs() }.writeText("x")
        queueService.add(MediaItem("Another Osugol", year = 2021, type = MediaType.Movie, id = "{tmdb-9}"))

        runUntil("the queue entry to be checked", downloadMonitor::checkForQueueEntries) { queueService.getQueue().isEmpty() }

        assertThat(transferService.getAll()).isEmpty()
        assertThat(web.requestsTo("apibay.org")).describedAs("not searched").isEmpty()
    }

    @Test
    fun shouldDropATitleNoTorrentIsFoundFor() {
        web.on("apibay.org/q.php?q=Third+Osugol") { "[]" }
        // the engine answers other searches
        web.on("apibay.org/q.php?q=blue") { """[{"name":"Blue","info_hash":"$hash","seeders":"1","leechers":"0","status":"member","size":"1"}]""" }
        queueService.add(MediaItem("Third Osugol", year = 2022, type = MediaType.Movie, id = "{tmdb-10}"))

        runUntil("the queue entry to be searched", downloadMonitor::checkForQueueEntries) { queueService.getQueue().isEmpty() }

        assertThat(web.requestsTo("q.php?q=Third+Osugol+2022")).isNotEmpty()
        assertThat(transferService.getAll()).isEmpty()
    }

    @Test
    fun shouldKeepATitleWhenNoSearchEngineAnswers() {
        web.onStatus("apibay.org", 503)
        queueService.add(MediaItem("Fourth Osugol", year = 2023, type = MediaType.Movie, id = "{tmdb-11}"))

        // the engines are asked whether they answer at all once the search found nothing
        runUntil("the search", downloadMonitor::checkForQueueEntries) { web.requestsTo("q.php?q=blue").isNotEmpty() }
        Thread.sleep(500)

        assertThat(queueService.getQueue().map { it.title }).containsExactly("Fourth Osugol")
        assertThat(transferService.getAll()).isEmpty()
        // and it waits before it is searched again
        downloadMonitor.checkForQueueEntries()
        Thread.sleep(500)
        assertThat(web.requestsTo("q.php?q=Fourth+Osugol")).hasSize(1)
    }
}
