package boat.app

import boat.jobs.DownloadMonitor
import boat.media.MediaItem
import boat.media.MediaType
import boat.queue.QueueService
import boat.transfer.QualityUpgrade
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.hoster.HosterGateway
import boat.download.TransferCommands
import boat.transfer.TransferService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.annotation.DirtiesContext
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * What happens to a transfer after something went wrong, through the real services: an upload to the drive which
 * fails until it is given up on and is then restarted, and the cleanup, which keeps errors and failed uploads for a
 * while and then removes them together with their torrent at the hoster. Only the internet ([FakeWeb]: the hoster)
 * and rclone ([FakeRclone]) are replaced. These are the rules the queue and the cleanup must keep when they move out
 * of `DownloadMonitor`.
 */
// the services keep what they saw (the transfers at the hoster, the checked folders), the other tests get a fresh start
@DirtiesContext
internal class TransferRetentionFlowTest : BoatSpringTest() {

    @Autowired
    lateinit var downloadMonitor: DownloadMonitor

    @Autowired
    lateinit var transferService: TransferService

    @Autowired
    lateinit var hosters: HosterGateway

    @Autowired
    lateinit var commands: TransferCommands

    @Autowired
    lateinit var queueService: QueueService

    /** The torrents at the hoster by their id, with the status the hoster gives them ("finished", "error"...). */
    private val atHoster = ConcurrentHashMap<String, String>()

    private val releaseName = "Etifan.2019.1080p.WEB.x264-GRP"
    private val fileLink = "https://dl.hoster.example/files/$releaseName.mkv"

    @BeforeEach
    fun setUp() {
        // the hoster is asked every time instead of after 10 s, the context isn't used after this class
        hosters.transfersTtl = java.time.Duration.ZERO
        atHoster.clear()
        hoster()
    }

    private fun hoster() {
        val api = "www.premiumize.me/api"
        web.on("$api/account/info") { """{"status":"success","limit_used":0.1}""" }
        web.on("www.premiumize.me/account?") { "<html><body></body></html>" }
        web.on("$api/transfer/list") {
            val transfers = atHoster.entries.sortedBy { it.key }.joinToString(",") { (id, status) ->
                """{"id":"$id","name":"$releaseName","status":"$status","message":"","progress":${if (status == "finished") 1 else 0},
                    "src":"magnet:?xt=urn:btih:${hashOf(id)}","folder_id":"folder-$id","file_id":null}"""
            }
            """{"status":"success","transfers":[$transfers]}"""
        }
        web.on("$api/folder/list?id=folder-") {
            """{"status":"success","content":[{"id":"file-1","name":"$releaseName.mkv","type":"file","size":2000000000,"link":"$fileLink"}]}"""
        }
        web.on("$api/transfer/delete") { request ->
            atHoster.remove(request.body.orEmpty().substringAfter("id=").substringBefore('&'))
            """{"status":"success"}"""
        }
    }

    /** A made up info hash per torrent, so that no two torrents match each other's transfer. */
    private fun hashOf(remoteId: String) = remoteId.hashCode().toUInt().toString(16).padStart(40, '0')

    /** A transfer at the hoster, saved as it was [ago] (saving through the [TransferService] would make it new). */
    private fun transfer(remoteId: String, status: TransferStatus, ago: Duration): Transfer {
        val then = Instant.now().minus(ago)
        val transfer = Transfer(
            hosterName = releaseName, remoteId = remoteId, source = "Premiumize", uri = "magnet:?xt=urn:btih:${hashOf(remoteId)}",
            transferStatus = status, updated = then, errorSince = if (status.isError()) then else null,
        )
        mongoTemplate.save(transfer)
        return transfer
    }

    private fun statusOf(transfer: Transfer): TransferStatus? = transferService.getById(transfer.id)?.transferStatus

    private fun deletedAtHoster(remoteId: String) = web.requestsTo("transfer/delete").any { it.body == "id=$remoteId" }

    /** Runs the `@Async` [job] until [condition] holds, a job which is still running skips the next call. */
    private fun runUntil(what: String, job: () -> Unit, condition: () -> Boolean) {
        val end = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        job()
        var calls = 1
        while (!condition()) {
            check(System.nanoTime() < end) { "timed out waiting for $what after $calls calls" }
            Thread.sleep(100)
            if (calls % 5 == 0) job()
            calls++
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) = runUntil(what, {}, condition)

    private fun filesInTheDrive() = rclone.drive.walkTopDown().filter { it.isFile }.map { it.relativeTo(rclone.drive).path }.toList()

    @Test
    fun shouldGiveUpOnAFailingUploadKeepTheFilesAndUploadThemAfterARestart() {
        atHoster["remote-1"] = "finished"
        val transfer = transfer("remote-1", TransferStatus.READY_TO_BE_DOWNLOADED, Duration.ofMinutes(5))
        rclone.failUploads = true

        // the first try and two retries, each run of the (asynchronous) job tries once; then it is given up on
        runUntil("the upload to be given up on", downloadMonitor::checkForDownloadableTorrents) {
            statusOf(transfer) == TransferStatus.UPLOAD_TO_DRIVE_FAILED
        }

        val failed = transferService.getById(transfer.id)!!
        assertThat(failed.transferStatus).isEqualTo(TransferStatus.UPLOAD_TO_DRIVE_FAILED)
        assertThat(failed.failedUploadsToDrive).isEqualTo(3)
        assertThat(failed.feedbackMessage).contains("3 times", "files kept on the multifilehoster")
        assertThat(rclone.calls.filter { it.contains("copyurl") }).hasSize(3)
        // given up on: not tried again, and the files stay at the hoster for a restart
        downloadMonitor.checkForDownloadableTorrents()
        Thread.sleep(500)
        assertThat(rclone.calls.filter { it.contains("copyurl") }).hasSize(3)
        downloadMonitor.clearTransferAndTorrentsWithErrors()
        assertThat(statusOf(transfer)).isEqualTo(TransferStatus.UPLOAD_TO_DRIVE_FAILED)
        assertThat(atHoster).containsKey("remote-1")
        assertThat(deletedAtHoster("remote-1")).isFalse()

        // the drive works again: the files are still finished at the hoster, the restart uploads them again
        rclone.failUploads = false
        assertThat(commands.restartTransfer(transfer.id)).contains("uploading to the drive again")
        val restarted = transferService.getById(transfer.id)!!
        assertThat(restarted.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(restarted.failedUploadsToDrive).isZero()

        runUntil("the transfer to be done", downloadMonitor::checkForDownloadableTorrents) { transferService.getById(transfer.id) == null }
        assertThat(filesInTheDrive()).singleElement().asString().endsWith(".mkv")
        assertThat(File(rclone.drive, filesInTheDrive().single()).readText()).isEqualTo(fileLink)
        // once the files are in the drive, they are removed at the hoster
        assertThat(deletedAtHoster("remote-1")).isTrue()
        assertThat(atHoster).doesNotContainKey("remote-1")
    }

    @Test
    fun shouldAddATransferAgainWhichIsGoneFromTheHosterWhenItIsRestarted() {
        val transfer = transfer("remote-2", TransferStatus.UPLOAD_TO_DRIVE_FAILED, Duration.ofDays(1))
        web.on("www.premiumize.me/api/cache/check") { """{"status":"success","response":[false]}""" }

        assertThat(commands.restartTransfer(transfer.id)).contains("adding to Premiumize again")

        val restarted = transferService.getById(transfer.id)!!
        assertThat(restarted.transferStatus).isEqualTo(TransferStatus.ADDED)
        assertThat(restarted.remoteId).isNull()
    }

    @Test
    fun shouldKeepErrorsAndFailedUploadsForAWhileAndThenRemoveThemWithTheirTorrent() {
        // an error stays visible for a day, its torrent at the hoster with it
        atHoster["remote-1"] = "error"
        val oldError = transfer("remote-1", TransferStatus.ERROR, Duration.ofHours(boat.download.TransferCleanup.ERROR_VISIBLE_HOURS + 1))
        atHoster["remote-2"] = "error"
        val recentError = transfer("remote-2", TransferStatus.ERROR, Duration.ofHours(1))
        // a failed upload keeps its finished files at the hoster for a week, for a restart
        atHoster["remote-3"] = "finished"
        val oldFailedUpload = transfer("remote-3", TransferStatus.UPLOAD_TO_DRIVE_FAILED, boat.download.TransferCleanup.FAILED_UPLOAD_KEPT.plusHours(1))
        atHoster["remote-4"] = "finished"
        val recentFailedUpload = transfer("remote-4", TransferStatus.UPLOAD_TO_DRIVE_FAILED, Duration.ofDays(2))
        // an error at the hoster nothing waits for
        atHoster["remote-5"] = "error"
        // a download whose torrent is gone from the hoster
        val goneFromTheHoster = transfer("remote-6", TransferStatus.DOWNLOADING_TO_MULTIHOSTER, Duration.ofDays(2))
        // a download which doesn't get anywhere at the hoster, e.g. without seeders
        atHoster["remote-7"] = "running"
        val stalled = transfer("remote-7", TransferStatus.DOWNLOADING_TO_MULTIHOSTER, boat.download.TransferCleanup.STALLED_AT_HOSTER.plusHours(1))
        // finished at the hoster and waiting for traffic or space, as long as it takes
        atHoster["remote-8"] = "finished"
        val waiting = transfer("remote-8", TransferStatus.READY_TO_BE_DOWNLOADED, Duration.ofDays(30))

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        assertThat(statusOf(oldError)).isNull()
        assertThat(deletedAtHoster("remote-1")).isTrue()
        assertThat(statusOf(recentError)).isEqualTo(TransferStatus.ERROR)
        assertThat(deletedAtHoster("remote-2")).isFalse()

        assertThat(statusOf(oldFailedUpload)).isNull()
        assertThat(deletedAtHoster("remote-3")).isTrue()
        assertThat(statusOf(recentFailedUpload)).isEqualTo(TransferStatus.UPLOAD_TO_DRIVE_FAILED)
        assertThat(deletedAtHoster("remote-4")).isFalse()

        assertThat(deletedAtHoster("remote-5")).isTrue()
        assertThat(statusOf(goneFromTheHoster)).isNull()
        assertThat(statusOf(stalled)).isNull()
        assertThat(deletedAtHoster("remote-7")).isTrue()
        assertThat(statusOf(waiting)).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(deletedAtHoster("remote-8")).isFalse()

        assertThat(atHoster.keys).containsExactlyInAnyOrder("remote-2", "remote-4", "remote-8")
        // each torrent is deleted once
        assertThat(web.requestsTo("transfer/delete").map { it.body.orEmpty().substringAfter("id=").substringBefore('&') })
            .containsExactlyInAnyOrder("remote-1", "remote-3", "remote-5", "remote-7")
    }

    @Test
    fun shouldNotRemoveATransferWhenTheHosterCantBeAsked() {
        web.onStatus("www.premiumize.me/api/transfer/list", 503)
        val downloading = transfer("remote-1", TransferStatus.DOWNLOADING_TO_MULTIHOSTER, Duration.ofDays(5))

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        // without a list of the hoster it isn't known whether the torrent is still there
        assertThat(statusOf(downloading)).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
    }

    @Test
    fun `what a better quality is wanted for survives the database`() {
        val transfer = Transfer(hosterName = releaseName, season = 2, upgrade = QualityUpgrade(1080, listOf(3, 4), isSmaller = true))
        val wanted = MediaItem("Etifan", type = MediaType.Series, id = "{tvdb-1}", season = 2, episode = 3, minimumHeight = 1080)
        try {
            transferService.save(transfer)
            queueService.add(wanted)

            assertThat(transferService.getById(transfer.id)!!.upgrade).isEqualTo(QualityUpgrade(1080, listOf(3, 4), isSmaller = true))
            assertThat(queueService.getQueue()).contains(wanted)
        } finally {
            queueService.remove(wanted)
            transferService.getById(transfer.id)?.let { transferService.delete(it) }
        }
    }
}
