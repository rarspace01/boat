package boat.hoster

import boat.core.HttpHelper
import boat.expectedErrors
import boat.search.SearchHit
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * Answers of Premiumize which are errors, empty or don't fit the question: nothing fails, the answer is taken as
 * unknown.
 */
internal class PremiumizeErrorAnswersTest {

    private val httpHelper: HttpHelper = mockk(relaxed = true)
    private val premiumize = TestHosters.premiumize(httpHelper)

    private val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40) + "&dn=Kolu.Pabi"

    private fun transfer(id: String, src: String = "", message: String = "") =
        """{"id":"$id","name":"Kolu Pabi","status":"running","src":"$src","message":"$message","progress":0.5,"folder_id":"f","file_id":""}"""

    private fun transfers(vararg entries: String) = """{"status":"success","transfers":[${entries.joinToString(",")}]}"""

    private fun file(id: String, name: String) = """{"id":"$id","name":"$name","type":"file","size":1000,"link":"https://dl.example/$name"}"""

    private fun folder(id: String) = """{"id":"$id","name":"$id","type":"folder"}"""

    private fun content(vararg entries: String) = """{"status":"success","content":[${entries.joinToString(",")}]}"""

    private fun singleFileTorrent(folderId: String?) = HosterTransfer("Premiumize", name = "Ivakisaka", fileId = "f1", folderId = folderId)

    @Test
    fun shouldTellTheAnswerOfATransferWhichCouldNotBeAdded() {
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returns transfers()
        every { httpHelper.getPage(match { it.contains("transfer/create") }, anyNullable(), any(), any()) } returns """{"status":"error","message":"not enough space"}"""

        val result = premiumize.addToDownloadQueue(magnet)

        assertThat(result.message).contains("not enough space")
        assertThat(result.remoteId).isNull()
    }

    @Test
    fun shouldTakeABrokenAnswerOfAnAddAsNotAdded() {
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returns transfers()
        every { httpHelper.getPage(match { it.contains("transfer/create") }, anyNullable(), any(), any()) } returns "<html>maintenance</html>"

        assertThat(premiumize.addToDownloadQueue(magnet).remoteId).isNull()
        every { httpHelper.getPage(match { it.contains("transfer/create") }, anyNullable(), any(), any()) } returns """{"status":"success","id":""}"""
        assertThat(premiumize.addToDownloadQueue(magnet).remoteId).isNull()
    }

    @Test
    fun shouldTakeTheTransferListedAfterTheAdd() {
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returnsMany listOf(
            transfers(transfer("old")),
            transfers(transfer("old"), transfer("new", src = magnet, message = "3.5 MB/s from 12 peers, 50%, 2 hours left")),
        )
        every { httpHelper.getPage(match { it.contains("transfer/create") }, anyNullable(), any(), any()) } returns """{"status":"success","id":"created"}"""

        assertThat(premiumize.addToDownloadQueue(magnet).remoteId).isEqualTo("new")
    }

    @Test
    fun shouldReadTheSpeedAndTheTimeLeftOfATransfer() {
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returns transfers(
            transfer("1", message = "1 MB/s from 3 peers, 10%, 2 days left"),
            transfer("2", message = "no speed, 10%, 5 mins left"),
            transfer("3", message = "1 KB/s, 10%, about 7 secs left"),
            transfer("4", message = "1 KB/s, 10%, soon"),
            """{"id":"5"}""",
        )

        val listed = expectedErrors(Premiumize::class.java) {
            assertThat(premiumize.getTransfers().map { it.eta }).containsExactly(
                Duration.ofDays(2), Duration.ofMinutes(5), Duration.ofSeconds(7), Duration.ZERO
            )
        }

        // the transfer without fields is left out
        assertThat(listed).hasSize(1)
    }

    @Test
    fun shouldListNoTransfersOfABrokenAnswer() {
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returns "<html>maintenance</html>"

        expectedErrors(Premiumize::class.java) { assertThat(premiumize.getTransfers()).isEmpty() }
    }

    @Test
    fun shouldFindNoFileIfTheFolderOfASingleFileTransferCannotBeRead() {
        every { httpHelper.getPage(match { it.contains("folder/list?id=folder-1&") }, anyNullable(), any(), any()) } returns "<html>maintenance</html>"

        expectedErrors(Premiumize::class.java) { assertThat(premiumize.getFiles(singleFileTorrent("folder-1"))).isEmpty() }
    }

    @Test
    fun shouldLookInTheRootForASingleFileTransferWithoutAFolder() {
        every { httpHelper.getPage(match { it.contains("folder/list?includebreadcrumbs") }, anyNullable(), any(), any()) } returns content(file("f1", "Ivakisaka.mkv"))

        assertThat(premiumize.getFiles(singleFileTorrent("null")).map { it.name }).containsExactly("Ivakisaka.mkv")
        assertThat(premiumize.getFiles(singleFileTorrent(" ")).map { it.name }).containsExactly("Ivakisaka.mkv")
    }

    @Test
    fun shouldFindNoFileOfASingleFileTransferWhichIsNowhere() {
        // the sub folder lists itself, it is looked through once
        every { httpHelper.getPage(match { it.contains("folder/list?includebreadcrumbs") }, anyNullable(), any(), any()) } returns content(folder("sub"), file("f2", "Other.mkv"))
        every { httpHelper.getPage(match { it.contains("folder/list?id=sub&") }, anyNullable(), any(), any()) } returns content(folder("sub"))

        val warnings = expectedErrors(Premiumize::class.java) { assertThat(premiumize.getFiles(singleFileTorrent(null))).isEmpty() }

        assertThat(warnings.single().formattedMessage).contains("not found")
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("folder/list?id=sub&") }, anyNullable(), any(), any()) }
    }

    @Test
    fun shouldFindNoFileOfASingleFileTransferWithoutALink() {
        every { httpHelper.getPage(match { it.contains("folder/list?id=folder-1&") }, anyNullable(), any(), any()) } returns
                content("""{"id":"f1","name":"Ivakisaka.mkv","type":"file"}""")

        expectedErrors(Premiumize::class.java) { assertThat(premiumize.getFiles(singleFileTorrent("folder-1"))).isEmpty() }
    }

    @Test
    fun shouldSkipAnEntryOfAnUnknownTypeInASubFolder() {
        every { httpHelper.getPage(match { it.contains("id=root") }, anyNullable(), any(), any()) } returns content(folder("sub"))
        every { httpHelper.getPage(match { it.contains("id=sub") }, anyNullable(), any(), any()) } returns content(file("1", "a.mkv"), """{"type":"link","name":"odd"}""")

        val errors = expectedErrors(Premiumize::class.java) {
            assertThat(premiumize.getFiles(HosterTransfer("Test", folderId = "root")).map { it.name }).containsExactly("sub/a.mkv")
        }

        assertThat(errors.single().formattedMessage).contains("link")
    }

    @Test
    fun shouldAskForTheCacheAgainIfTheFirstAnswerIsEmpty() {
        val hit = SearchHit("Test", magnetUri = magnet)
        every { httpHelper.getPage(match { it.contains("cache/check") }, anyNullable(), any(), any()) } returnsMany listOf("", """{"status":"success","response":[true]}""")

        assertThat(premiumize.cachedTorrentIds(listOf(hit))).containsExactly(hit.torrentId)
    }

    @Test
    fun shouldTakeNothingAsCachedOfAnAnswerWhichDoesNotFit() {
        val hits = listOf(SearchHit("Test", magnetUri = magnet), SearchHit("Test", magnetUri = magnet.replace('a', 'b')))
        listOf("[]", """{"status":"error"}""", """{"response":null}""", """{"response":[true]}""").forEach { answer ->
            every { httpHelper.getPage(match { it.contains("cache/check") }, anyNullable(), any(), any()) } returns answer

            expectedErrors(Premiumize::class.java) { assertThat(premiumize.cachedTorrentIds(hits)).describedAs(answer).isEmpty() }
        }
    }

    @Test
    fun shouldLogADeleteWhichFailed() {
        every { httpHelper.getPage(match { it.contains("transfer/delete") }, anyNullable(), any(), any()) } returns """{"status":"error"}"""

        val errors = expectedErrors(Premiumize::class.java) { premiumize.delete(HosterTransfer("Premiumize", remoteId = "1")) }

        assertThat(errors.single().formattedMessage).contains("Deleting failed")
    }

    @Test
    fun shouldTakeNoTrafficOfABrokenAccountAnswer() {
        every { httpHelper.getPage(any()) } returns "<html>maintenance</html>"
        every { httpHelper.getPage(any(), anyNullable(), any(), any()) } returns "<html>maintenance</html>"

        assertThat(premiumize.getRemainingTrafficInMB()).isZero
    }
}
