package boat.hoster

import boat.expectedErrors
import boat.transfer.TransferStatus
import boat.search.SearchHit
import boat.core.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

internal class PremiumizeParsingTest {

    private val httpHelper: HttpHelper = mockk(relaxed = true)
    private val premiumize = TestHosters.premiumize(httpHelper)

    private fun torrents(count: Int): List<SearchHit> = (0 until count).map { index ->
        SearchHit("Test", magnetUri = "magnet:?xt=urn:btih:" + String.format("%040x", index) + "&dn=Torrent$index")
    }

    private fun answerCacheCheckWithAllCached() {
        every { httpHelper.getPage(match { it.contains("cache/check") }, anyNullable(), any(), any()) } answers {
            val numberOfItems = secondArg<String>().split("items%5B%5D=").size - 1
            "{\"status\":\"success\",\"response\":[" + List(numberOfItems) { "true" }.joinToString(",") + "]}"
        }
    }

    @Test
    fun shouldCheckCacheStateOfAllTorrentsIfMoreThanOneBatch() {
        // Given
        val torrents = torrents(250)
        answerCacheCheckWithAllCached()
        // When
        val cached = premiumize.cachedTorrentIds(torrents)
        // Then
        assertThat(cached).containsExactlyInAnyOrderElementsOf(torrents.map { it.torrentId })
        verify(exactly = 3) { httpHelper.getPage(match { it.contains("cache/check") }, anyNullable(), any(), any()) }
    }

    @Test
    fun shouldCheckCacheStateOfLastTorrentIfOneMoreThanBatchSize() {
        // Given
        val torrents = torrents(101)
        answerCacheCheckWithAllCached()
        // When
        val cached = premiumize.cachedTorrentIds(torrents)
        // Then
        assertThat(cached).contains(torrents.last().torrentId)
    }

    @Test
    fun shouldCheckCacheStateOfSingleBatch() {
        // Given
        val torrents = torrents(100)
        answerCacheCheckWithAllCached()
        // When
        val cached = premiumize.cachedTorrentIds(torrents)
        // Then
        assertThat(cached).containsExactlyInAnyOrderElementsOf(torrents.map { it.torrentId })
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("cache/check") }, anyNullable(), any(), any()) }
    }

    private fun transferJson(id: String, message: String) =
        "{\"id\":\"$id\",\"name\":\"Name $id\",\"message\":\"$message\",\"status\":\"running\",\"progress\":0.5," +
                "\"src\":\"magnet:?xt=urn:btih:abc$id\",\"folder_id\":\"folder$id\",\"file_id\":\"file$id\"}"

    private fun givenTransferList(vararg transfers: String) {
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returns
                "{\"status\":\"success\",\"transfers\":[" + transfers.joinToString(",") + "]}"
    }

    @Test
    fun shouldParseTheSpeedOfATransferMessage() {
        givenTransferList(
            transferJson("1", "3.5 MB/s from 12 peers, 50% done, 2 days left"),
            transferJson("2", "Downloading, 50% done, 2 days left"),
        )

        assertThat(premiumize.getTransfers().map { it.speedBytesPerSecond }).containsExactly(3_500_000L, 0L)
    }

    @Test
    fun shouldParseRemoteTorrents() {
        // Given
        givenTransferList(transferJson("1", "Downloading, 50% done, 2 days left"))
        // When
        val hosterTransfers = premiumize.getTransfers()
        // Then
        assertThat(hosterTransfers).hasSize(1)
        val torrent = hosterTransfers.first()
        assertThat(torrent.remoteId).isEqualTo("1")
        assertThat(torrent.name).isEqualTo("Name 1")
        assertThat(torrent.folderId).isEqualTo("folder1")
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
        val etas = premiumize.getTransfers().map { it.eta }
        // Then
        assertThat(etas).containsExactly(Duration.ofHours(1), Duration.ofMinutes(3), Duration.ofSeconds(1), Duration.ZERO)
    }

    @Test
    fun shouldSkipMalformedTransferButKeepTheOthers() {
        // Given
        val transferWithoutMessage = "{\"id\":\"2\",\"name\":\"Broken\",\"status\":\"running\",\"progress\":0.1}"
        givenTransferList(transferJson("1", "Downloading, 50% done, 1 hour left"), transferWithoutMessage, transferJson("3", ""))
        // When
        var hosterTransfers = emptyList<HosterTransfer>()
        val errors = expectedErrors(Premiumize::class.java) { hosterTransfers = premiumize.getTransfers() }
        // Then
        assertThat(errors.map { it.formattedMessage }).singleElement().asString().startsWith("couldn't parse transfer:")
        assertThat(hosterTransfers.map { it.remoteId }).containsExactly("1", "3")
    }

    @Test
    fun shouldReturnNoRemoteTorrentsForInvalidResponse() {
        // Given
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returns "<html>502 Bad Gateway</html>"
        // When
        var hosterTransfers = emptyList<HosterTransfer>()
        val errors = expectedErrors(Premiumize::class.java) { hosterTransfers = premiumize.getTransfers() }
        // Then
        assertThat(errors.map { it.formattedMessage }).singleElement().asString().startsWith("couldn't parse transfers:")
        assertThat(hosterTransfers).isEmpty()
    }

    @Test
    fun shouldListFilesOfFolderAndSubfolder() {
        every { httpHelper.getPage(match { it.contains("id=root") }, anyNullable(), any(), any()) } returns
                """{"content":[{"type":"folder","id":"sub","name":"Sub"},{"type":"file","id":"1","name":"a.mkv","size":10,"link":"http://a"}]}"""
        every { httpHelper.getPage(match { it.contains("id=sub") }, anyNullable(), any(), any()) } returns
                """{"content":[{"type":"file","id":"2","name":"b.mkv","size":20,"link":"http://b"}]}"""

        val files = premiumize.getFiles(HosterTransfer("Test", folderId = "root"))

        assertThat(files.map { it.name }).containsExactlyInAnyOrder("a.mkv", "Sub/b.mkv")
    }

    @Test
    fun shouldReturnNoFilesInsteadOfAPartialListIfASubfolderFails() {
        every { httpHelper.getPage(match { it.contains("id=root") }, anyNullable(), any(), any()) } returns
                """{"content":[{"type":"file","id":"1","name":"a.mkv","size":10,"link":"http://a"},{"type":"folder","id":"sub","name":"Sub"}]}"""
        every { httpHelper.getPage(match { it.contains("id=sub") }, anyNullable(), any(), any()) } returns "not json"

        val files = premiumize.getFiles(HosterTransfer("Test", folderId = "root"))

        assertThat(files).isEmpty()
    }

    @Test
    fun shouldReturnNoFilesIfAFileHasNoLink() {
        every { httpHelper.getPage(match { it.contains("id=root") }, anyNullable(), any(), any()) } returns
                """{"content":[{"type":"file","id":"1","name":"a.mkv","size":10}]}"""

        val files = premiumize.getFiles(HosterTransfer("Test", folderId = "root"))

        assertThat(files).isEmpty()
    }

    private fun file(id: String, name: String) =
        "{\"id\":\"$id\",\"name\":\"$name\",\"type\":\"file\",\"size\":1000,\"link\":\"https://dl.example/$name\"}"

    private fun folder(id: String) = "{\"id\":\"$id\",\"name\":\"$id\",\"type\":\"folder\"}"

    private fun content(vararg entries: String) = "{\"status\":\"success\",\"content\":[" + entries.joinToString(",") + "]}"

    private fun singleFileTorrent(folderId: String?) = HosterTransfer("Premiumize", name = "Ivakisaka", fileId = "f1", folderId = folderId)

    @Test
    fun shouldFindTheFileOfASingleFileTransferWithoutListingTheOtherFolders() {
        every { httpHelper.getPage(match { it.contains("folder/list") && !it.contains("id=") }, anyNullable(), any(), any()) } returns
                content(folder("other1"), folder("other2"), file("f1", "Ivakisaka.mkv"))

        val files = premiumize.getFiles(singleFileTorrent(folderId = null))

        assertThat(files.map { it.name }).containsExactly("Ivakisaka.mkv")
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("folder/list") }, anyNullable(), any(), any()) }
    }

    @Test
    fun shouldLookInTheFolderOfASingleFileTransfer() {
        every { httpHelper.getPage(match { it.contains("folder/list?id=folder-1&") }, anyNullable(), any(), any()) } returns content(file("f1", "Ivakisaka.mkv"))

        val files = premiumize.getFiles(singleFileTorrent(folderId = "folder-1"))

        assertThat(files.map { it.name }).containsExactly("Ivakisaka.mkv")
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("folder/list") }, anyNullable(), any(), any()) }
    }

    @Test
    fun shouldSkipAFolderWhichCantBeReadWhileLookingForTheFileOfASingleFileTransfer() {
        every { httpHelper.getPage(match { it.contains("folder/list") && !it.contains("id=") }, anyNullable(), any(), any()) } returns
                content(folder("broken"), folder("sub"))
        every { httpHelper.getPage(match { it.contains("folder/list?id=broken&") }, anyNullable(), any(), any()) } returns "<html>maintenance</html>"
        every { httpHelper.getPage(match { it.contains("folder/list?id=sub&") }, anyNullable(), any(), any()) } returns content(file("f1", "Ivakisaka.mkv"))

        var files = emptyList<boat.core.TorrentFile>()
        val warnings = expectedErrors(Premiumize::class.java) { files = premiumize.getFiles(singleFileTorrent(folderId = null)) }

        assertThat(files.map { it.name }).containsExactly("Ivakisaka.mkv")
        assertThat(warnings.single().formattedMessage).contains("broken")
    }

    private fun finishedJson(id: String, folderId: String?, fileId: String?) =
        """{"id":"$id","name":"Name $id","message":"","status":"finished","progress":1,"folder_id":${folderId?.let { "\"$it\"" }},"file_id":${fileId?.let { "\"$it\"" }}}"""

    @Test
    fun shouldReadTheSizeOfARunningTransferFromItsMessage() {
        givenTransferList(
            transferJson("1", "3.5 MB/s from 12 peers, 12% of 2 GiB, 2 days left"),
            transferJson("2", "3.5 MB/s from 12 peers, 50% done, 2 days left"),
        )

        assertThat(premiumize.withSizes(premiumize.getTransfers()).map { it.size }).containsExactly("2.00 GiB", "")
        verify(exactly = 0) { httpHelper.getPage(match { !it.contains("transfer/list") }, anyNullable(), any(), any()) }
    }

    @Test
    fun shouldAskOnceForTheSizeOfAFinishedTransfer() {
        givenTransferList(finishedJson("1", "folder-1", null), finishedJson("2", "shared", "f2"), finishedJson("3", null, null))
        every { httpHelper.getPage(match { it.contains("folder/list?id=folder-1&") }, anyNullable(), any(), any()) } returns
                content(file("a", "a.mkv"), file("b", "b.mkv"), file("c", "c.srt"))
        every { httpHelper.getPage(match { it.contains("item/details?id=f2") }, anyNullable(), any(), any()) } returns """{"status":"success","size":2048}"""

        repeat(2) {
            assertThat(premiumize.withSizes(premiumize.getTransfers()).map { it.size }).containsExactly("2.93 KiB", "2.00 KiB", "")
        }
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("folder/list") }, anyNullable(), any(), any()) }
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("item/details") }, anyNullable(), any(), any()) }
    }

    @Test
    fun shouldAskAgainForASizeWhichCouldNotBeRead() {
        givenTransferList(finishedJson("1", null, "f1"))
        every { httpHelper.getPage(match { it.contains("item/details") }, anyNullable(), any(), any()) } returnsMany
                listOf("<html>maintenance</html>", """{"status":"success","size":2048}""")

        expectedErrors(Premiumize::class.java) { assertThat(premiumize.withSizes(premiumize.getTransfers()).single().size).isEmpty() }
        assertThat(premiumize.withSizes(premiumize.getTransfers()).single().size).isEqualTo("2.00 KiB")
    }
}
