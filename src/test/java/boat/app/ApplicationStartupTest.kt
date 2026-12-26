package boat.app

import boat.web.admin.AdminController
import boat.web.admin.DuplicateController
import boat.web.admin.FileBrowserController
import boat.web.admin.LibraryCleanupController
import boat.web.admin.RenameRunController
import boat.Application
import boat.web.ProgressController
import boat.web.QueueController
import boat.web.SearchController
import boat.jobs.DownloadMonitor
import boat.rename.RenameRunCommand
import boat.library.CloudService
import boat.media.MediaItem
import boat.media.MediaType
import boat.queue.QueueService
import boat.queue.QueueEntry
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.hoster.HosterGateway
import boat.download.DriveUploader
import boat.transfer.TransferService
import boat.search.FakeReleases
import boat.search.SearchHit
import boat.search.TorrentSearchEngineService
import org.assertj.core.api.Assertions.assertThat
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringApplication
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationContext
import java.io.File

/** The whole application starts offline with its real wiring, and what it does on the start with older data. */
internal class ApplicationStartupTest : BoatSpringTest() {

    @Autowired
    lateinit var context: ApplicationContext

    @Autowired
    lateinit var transferService: TransferService

    @Autowired
    lateinit var queueService: QueueService

    @Autowired
    lateinit var hosters: HosterGateway

    @Autowired
    lateinit var uploader: DriveUploader

    @Test
    fun shouldStartWithAllItsParts() {
        listOf(
            SearchController::class, QueueController::class, ProgressController::class,
            AdminController::class, FileBrowserController::class, LibraryCleanupController::class, DuplicateController::class, RenameRunController::class)
            .forEach { assertThat(context.getBeansOfType(it.java)).describedAs(it.simpleName).hasSize(1) }
        assertThat(context.getBeansOfType(DownloadMonitor::class.java)).hasSize(1)
        assertThat(context).isInstanceOf(WebServerApplicationContext::class.java)
        assertThat(hosters.multifileHosterList.map { it.getName() }).containsExactly("Premiumize", "Alldebrid")
        assertThat(hosters.multifileHosterListForDownloads.map { it.getName() }).containsExactly("Premiumize", "Alldebrid", "Mediathek")
        // the engines are components, all of them are found
        val engines = context.getBean(TorrentSearchEngineService::class.java).getActiveSearchEngines().map { it.javaClass.simpleName }
        assertThat(engines).containsExactly("EZTV", "FileMood", "Knaben", "LimeTorrents", "NekoBT", "NyaaSi", "PirateBay", "TorrentsCSV", "YTS")
        assertThat(context.getBean(CloudService::class.java).isTargetFolderReady).isTrue
        // the fake rclone is used for the uploads too
        assertThat(uploader.isRcloneInstalled()).isTrue
    }

    @Test
    fun shouldLeaveOutTheStoredFakesInTheSearch() {
        val hash = "fedcba9876543210fedcba9876543210fedcba98"
        val fake = SearchHit("E", name = "Kolu.Pabi.S01E02", magnetUri = "magnet:?xt=urn:btih:$hash")
        context.getBean(FakeReleases::class.java).markFake(hash, fake.name, "no video in the files: a.exe")

        assertThat(context.getBean(TorrentSearchEngineService::class.java).withoutKnownFakes(listOf(fake))).isEmpty()
    }

    @Test
    fun shouldQueueWhatAFakeWasMeantForAgain() {
        val episode = MediaItem("Kolu Pabi", year = 2020, type = MediaType.Series, id = "{tvdb-77}", season = 1, episode = 2)

        uploader.onWantedAgain(listOf(episode))

        assertThat(queueService.getQueue()).contains(episode)
        queueService.remove(episode)
    }

    @Test
    fun shouldGiveOlderTransfersAVersion() {
        mongoTemplate.getCollection("transfer").insertOne(
            Document(mapOf("_id" to "old-1", "name" to "The Osugol", "transferStatus" to "ADDED", "source" to "Premiumize"))
        )

        transferService.addVersionToOlderTransfers()

        val transfer = transferService.getById("old-1")!!
        assertThat(transfer.version).isEqualTo(0L)
        transfer.feedbackMessage = "saved again"
        transferService.save(transfer)
        assertThat(transferService.getAll()).hasSize(1)
        assertThat(transferService.getById("old-1")!!.version).isEqualTo(1L)
    }

    @Test
    fun shouldMoveQueueEntriesToTheirCurrentIdInTheirPlace() {
        val item = MediaItem("The Osugol", year = 2020)
        mongoTemplate.save(QueueEntry.of(item, 1).copy(id = "The Osugol 2020 (old id)"))
        queueService.add(MediaItem("Another Osugol", year = 2021))

        queueService.updateIds()

        assertThat(mongoTemplate.findAll(QueueEntry::class.java).map { it.id })
            .containsExactlyInAnyOrder(QueueEntry.idOf(item), "Another Osugol (2021)")
        assertThat(queueService.getQueue().map { it.title }).containsExactly("The Osugol", "Another Osugol")
    }

    @Test
    fun shouldUploadAgainWhatARestartInterrupted() {
        transferService.save(Transfer(id = "t1", hosterName = "The Osugol", transferStatus = TransferStatus.UPLOADING_TO_DRIVE, progressInPercentage = 0.4))
        transferService.save(Transfer(id = "t2", hosterName = "Other", transferStatus = TransferStatus.ADDED))

        uploader.resumeInterruptedUploads()

        val interrupted = transferService.getById("t1")!!
        assertThat(interrupted.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(interrupted.progressInPercentage).isZero()
        assertThat(interrupted.feedbackMessage).isEqualTo("upload interrupted by a restart")
        assertThat(transferService.getById("t2")!!.transferStatus).isEqualTo(TransferStatus.ADDED)
    }

    @Test
    fun shouldRunTheRenameRunWithoutWebServer(@TempDir library: File) {
        val application = SpringApplication(Application::class.java)
        Application.configureForRenameRun(application)

        val args = Application.renameRunArgs(arrayOf("--${RenameRunCommand.OPTION}=${library.path}", "--logging.file.name=build/spring-tests.log"))
        val renameRun = application.run(*args)
        try {
            assertThat(renameRun).isNotInstanceOf(WebServerApplicationContext::class.java)
            // no Movies or Series-Shows folder in it
            assertThat(SpringApplication.exit(renameRun)).isEqualTo(RenameRunCommand.USAGE_ERROR)
        } finally {
            if (renameRun.isActive) renameRun.close()
        }
    }
}
