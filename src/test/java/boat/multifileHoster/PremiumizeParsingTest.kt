package boat.multifileHoster

import boat.expectedErrors
import boat.model.TransferStatus
import boat.torrent.SearchHit
import boat.torrent.Torrent
import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

internal class PremiumizeParsingTest {

    private val httpHelper: HttpHelper = mockk(relaxed = true)
    private val premiumize = Premiumize(httpHelper)

    private fun torrents(count: Int): List<SearchHit> = (0 until count).map { index ->
        SearchHit("Test").apply { magnetUri = "magnet:?xt=urn:btih:" + String.format("%040x", index) + "&dn=Torrent$index" }
    }

    private fun answerCacheCheckWithAllCached() {
        every { httpHelper.getPage(match { it.contains("cache/check") }) } answers {
            val numberOfItems = firstArg<String>().split("&items%5B%5D=").size - 1
            "{\"status\":\"success\",\"response\":[" + List(numberOfItems) { "true" }.joinToString(",") + "]}"
        }
    }

    @Test
    fun shouldCheckCacheStateOfAllTorrentsIfMoreThanOneBatch() {
        // Given
        val torrents = torrents(250)
        answerCacheCheckWithAllCached()
        // When
        premiumize.enrichCacheStateOfTorrents(torrents)
        // Then
        assertThat(torrents).allMatch { it.cached.contains("Premiumize") }
        verify(exactly = 3) { httpHelper.getPage(match { it.contains("cache/check") }) }
    }

    @Test
    fun shouldCheckCacheStateOfLastTorrentIfOneMoreThanBatchSize() {
        // Given
        val torrents = torrents(101)
        answerCacheCheckWithAllCached()
        // When
        premiumize.enrichCacheStateOfTorrents(torrents)
        // Then
        assertThat(torrents.last().cached).containsExactly("Premiumize")
    }

    @Test
    fun shouldCheckCacheStateOfSingleBatch() {
        // Given
        val torrents = torrents(100)
        answerCacheCheckWithAllCached()
        // When
        premiumize.enrichCacheStateOfTorrents(torrents)
        // Then
        assertThat(torrents).allMatch { it.cached.contains("Premiumize") }
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("cache/check") }) }
    }

    private fun transferJson(id: String, message: String) =
        "{\"id\":\"$id\",\"name\":\"Name $id\",\"message\":\"$message\",\"status\":\"running\",\"progress\":0.5," +
                "\"src\":\"magnet:?xt=urn:btih:abc$id\",\"folder_id\":\"folder$id\",\"file_id\":\"file$id\"}"

    private fun givenTransferList(vararg transfers: String) {
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns
                "{\"status\":\"success\",\"transfers\":[" + transfers.joinToString(",") + "]}"
    }

    @Test
    fun shouldParseTheSpeedOfATransferMessage() {
        givenTransferList(
            transferJson("1", "3.5 MB/s from 12 peers, 50% done, 2 days left"),
            transferJson("2", "Downloading, 50% done, 2 days left"),
        )

        assertThat(premiumize.getRemoteTorrents().map { it.speedBytesPerSecond }).containsExactly(3_500_000L, 0L)
    }

    @Test
    fun shouldParseRemoteTorrents() {
        // Given
        givenTransferList(transferJson("1", "Downloading, 50% done, 2 days left"))
        // When
        val remoteTorrents = premiumize.getRemoteTorrents()
        // Then
        assertThat(remoteTorrents).hasSize(1)
        val torrent = remoteTorrents.first()
        assertThat(torrent.remoteId).isEqualTo("1")
        assertThat(torrent.name).isEqualTo("Name 1")
        assertThat(torrent.folder_id).isEqualTo("folder1")
        assertThat(torrent.magnetUri).isEqualTo("magnet:?xt=urn:btih:abc1")
        assertThat(torrent.remoteTransferStatus).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        assertThat(torrent.remoteProgressInPercent).isEqualTo(0.5)
        assertThat(torrent.eta).isEqualTo(Duration.ofDays(2))
    }

    @Test
    fun shouldParseSingularAndApproximateEta() {
        // Given
        givenTransferList(
            transferJson("1", "Downloading, 50% done, 1 hour left"),
            transferJson("2", "Downloading, 50% done, about 3 mins left"),
            transferJson("3", "Downloading, 50% done, 1 second left"),
            transferJson("4", "Downloading, 50% done, unknown time left"),
        )
        // When
        val etas = premiumize.getRemoteTorrents().map { it.eta }
        // Then
        assertThat(etas).containsExactly(Duration.ofHours(1), Duration.ofMinutes(3), Duration.ofSeconds(1), Duration.ZERO)
    }

    @Test
    fun shouldSkipMalformedTransferButKeepTheOthers() {
        // Given
        val transferWithoutMessage = "{\"id\":\"2\",\"name\":\"Broken\",\"status\":\"running\",\"progress\":0.1}"
        givenTransferList(transferJson("1", "Downloading, 50% done, 1 hour left"), transferWithoutMessage, transferJson("3", ""))
        // When
        var remoteTorrents = emptyList<Torrent>()
        val errors = expectedErrors(Premiumize::class.java) { remoteTorrents = premiumize.getRemoteTorrents() }
        // Then
        assertThat(errors.map { it.formattedMessage }).singleElement().asString().startsWith("couldn't parse transfer:")
        assertThat(remoteTorrents.map { it.remoteId }).containsExactly("1", "3")
    }

    @Test
    fun shouldReturnNoRemoteTorrentsForInvalidResponse() {
        // Given
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns "<html>502 Bad Gateway</html>"
        // When
        var remoteTorrents = emptyList<Torrent>()
        val errors = expectedErrors(Premiumize::class.java) { remoteTorrents = premiumize.getRemoteTorrents() }
        // Then
        assertThat(errors.map { it.formattedMessage }).singleElement().asString().startsWith("couldn't parse transfers:")
        assertThat(remoteTorrents).isEmpty()
    }

    @Test
    fun shouldListFilesOfFolderAndSubfolder() {
        every { httpHelper.getPage(match { it.contains("id=root") }) } returns
                """{"content":[{"type":"folder","id":"sub","name":"Sub"},{"type":"file","id":"1","name":"a.mkv","size":10,"link":"http://a"}]}"""
        every { httpHelper.getPage(match { it.contains("id=sub") }) } returns
                """{"content":[{"type":"file","id":"2","name":"b.mkv","size":20,"link":"http://b"}]}"""

        val files = premiumize.getFilesFromTorrent(Torrent("Test").apply { folder_id = "root" })

        assertThat(files.map { it.name }).containsExactlyInAnyOrder("a.mkv", "Sub/b.mkv")
    }

    @Test
    fun shouldReturnNoFilesInsteadOfAPartialListIfASubfolderFails() {
        every { httpHelper.getPage(match { it.contains("id=root") }) } returns
                """{"content":[{"type":"file","id":"1","name":"a.mkv","size":10,"link":"http://a"},{"type":"folder","id":"sub","name":"Sub"}]}"""
        every { httpHelper.getPage(match { it.contains("id=sub") }) } returns "not json"

        val files = premiumize.getFilesFromTorrent(Torrent("Test").apply { folder_id = "root" })

        assertThat(files).isEmpty()
    }

    @Test
    fun shouldReturnNoFilesIfAFileHasNoLink() {
        every { httpHelper.getPage(match { it.contains("id=root") }) } returns
                """{"content":[{"type":"file","id":"1","name":"a.mkv","size":10}]}"""

        val files = premiumize.getFilesFromTorrent(Torrent("Test").apply { folder_id = "root" })

        assertThat(files).isEmpty()
    }

    private fun file(id: String, name: String) =
        "{\"id\":\"$id\",\"name\":\"$name\",\"type\":\"file\",\"size\":1000,\"link\":\"https://dl.example/$name\"}"

    private fun folder(id: String) = "{\"id\":\"$id\",\"name\":\"$id\",\"type\":\"folder\"}"

    private fun content(vararg entries: String) = "{\"status\":\"success\",\"content\":[" + entries.joinToString(",") + "]}"

    private fun singleFileTorrent(folderId: String?) = Torrent("Premiumize").apply {
        name = "Ivakisaka"
        file_id = "f1"
        folder_id = folderId
    }

    @Test
    fun shouldFindTheFileOfASingleFileTransferWithoutListingTheOtherFolders() {
        every { httpHelper.getPage(match { it.contains("folder/list") && !it.contains("id=") }) } returns
                content(folder("other1"), folder("other2"), file("f1", "Ivakisaka.mkv"))

        val files = premiumize.getFilesFromTorrent(singleFileTorrent(folderId = null))

        assertThat(files.map { it.name }).containsExactly("Ivakisaka.mkv")
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("folder/list") }) }
    }

    @Test
    fun shouldLookInTheFolderOfASingleFileTransfer() {
        every { httpHelper.getPage(match { it.contains("folder/list?id=folder-1&") }) } returns content(file("f1", "Ivakisaka.mkv"))

        val files = premiumize.getFilesFromTorrent(singleFileTorrent(folderId = "folder-1"))

        assertThat(files.map { it.name }).containsExactly("Ivakisaka.mkv")
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("folder/list") }) }
    }

    @Test
    fun shouldSkipAFolderWhichCantBeReadWhileLookingForTheFileOfASingleFileTransfer() {
        every { httpHelper.getPage(match { it.contains("folder/list") && !it.contains("id=") }) } returns
                content(folder("broken"), folder("sub"))
        every { httpHelper.getPage(match { it.contains("folder/list?id=broken&") }) } returns "<html>maintenance</html>"
        every { httpHelper.getPage(match { it.contains("folder/list?id=sub&") }) } returns content(file("f1", "Ivakisaka.mkv"))

        var files = emptyList<boat.torrent.TorrentFile>()
        val warnings = expectedErrors(Premiumize::class.java) { files = premiumize.getFilesFromTorrent(singleFileTorrent(folderId = null)) }

        assertThat(files.map { it.name }).containsExactly("Ivakisaka.mkv")
        assertThat(warnings.single().formattedMessage).contains("broken")
    }
}

