package boat.subscription

import boat.library.LibraryIndex
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.media.TheTVDBService.EpisodeNumbers
import boat.queue.QueueEntry
import boat.queue.QueueRepository
import boat.queue.QueueService
import boat.subscription.SubscriptionProcessor.CheckResult
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.Optional

internal class SubscriptionProcessorTest {

    private val today = LocalDate.of(2026, 12, 19)
    private val now = Instant.parse("2026-12-19T12:00:00Z")

    private val storedSubscriptions = LinkedHashMap<String, Subscription>()
    private val subscriptionRepository: SubscriptionRepository = mockk<SubscriptionRepository>().also { repo ->
        every { repo.existsById(any()) } answers { storedSubscriptions.containsKey(firstArg()) }
        every { repo.save(any<Subscription>()) } answers { firstArg<Subscription>().also { storedSubscriptions[it.id] = it } }
        every { repo.deleteById(any()) } answers { storedSubscriptions.remove(firstArg<String>()) }
        every { repo.findById(any()) } answers { Optional.ofNullable(storedSubscriptions[firstArg()]) }
        every { repo.findAllByOrderByCreatedAtAsc() } answers { storedSubscriptions.values.sortedBy { it.createdAt } }
    }
    private val subscriptionService = SubscriptionService(subscriptionRepository)

    private val storedQueue = LinkedHashMap<String, QueueEntry>()
    private val queueService = QueueService(mockk<QueueRepository>().also { repo ->
        every { repo.existsById(any()) } answers { storedQueue.containsKey(firstArg()) }
        every { repo.save(any<QueueEntry>()) } answers { firstArg<QueueEntry>().also { storedQueue[it.id] = it } }
        every { repo.insert(any<Iterable<QueueEntry>>()) } answers { firstArg<Iterable<QueueEntry>>().toList().onEach { storedQueue[it.id] = it } }
        every { repo.deleteById(any()) } answers { storedQueue.remove(firstArg<String>()) }
        every { repo.findAllByOrderBySequenceAsc() } answers { storedQueue.values.sortedBy { it.sequence } }
    })

    private val mediaProxyService: MediaProxyService = mockk()
    private val libraryIndex: LibraryIndex = mockk {
        every { isFilled } returns true
        every { findExistingFilesOf(any(), any(), any(), any()) } returns emptyList()
    }
    private val transferService: TransferService = mockk { every { getAll() } returns emptyList() }

    private val processor = SubscriptionProcessor(subscriptionService, mediaProxyService, libraryIndex, transferService, queueService, { today }, { now })

    private val season2 = Subscription.of(MediaItem("Dobi", "Dobi", 2017, MediaType.Series, "{tvdb-1}", season = 2), now.minusSeconds(60))!!

    /** Season 2 of the series with [aired] episodes out up to [today] and [upcoming] more to come. */
    private fun episodes(aired: Int, upcoming: Int = 0, laterSeason: Boolean = false) {
        every { mediaProxyService.episodeTable("{tvdb-1}") } returns
                (1..aired).map { EpisodeNumbers(2, it, null, today.minusWeeks((aired - it).toLong())) } +
                (1..upcoming).map { EpisodeNumbers(2, aired + it, null, today.plusWeeks(it.toLong())) } +
                (if (laterSeason) listOf(EpisodeNumbers(3, 1, null, null)) else emptyList())
    }

    private fun inLibrary(vararg episodes: Int) {
        every { libraryIndex.findExistingFilesOf("Dobi", "{tvdb-1}", 2, null) } returns
                episodes.map { "remote:Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi - S02E%02d - Name.mkv".format(it) }
    }

    private fun queued() = queueService.getQueue().map { it.season to it.episode }

    @Test
    fun shouldQueueTheMissingEpisodesAndKeepWhatItFound() {
        subscriptionService.add(season2)
        episodes(aired = 4, upcoming = 6)
        inLibrary(1, 3)

        val result = processor.check(season2)

        assertThat((result as CheckResult.Checked).queued).isEqualTo(2)
        assertThat(queued()).containsExactly(2 to 2, 2 to 4)
        // queued like a series selected on the search page, matched to its id
        assertThat(queueService.getQueue().first()).isEqualTo(MediaItem("Dobi", "Dobi", 2017, MediaType.Series, "{tvdb-1}", 2, 2))
        assertThat(subscriptionService.get(season2.id)).isEqualTo(season2.copy(lastCheckedAt = now, episodes = 10, aired = 4, inLibrary = 2))
    }

    @Test
    fun shouldQueueTheSeasonIfTheLibraryHasNothingOfIt() {
        subscriptionService.add(season2)
        episodes(aired = 3, upcoming = 2)

        processor.check(season2)

        // the queue takes a season pack then, or the episodes one by one
        assertThat(queued()).containsExactly(2 to null)
    }

    @Test
    fun shouldQueueASingleMissingEpisodeAsAnEpisode() {
        subscriptionService.add(season2)
        episodes(aired = 1, upcoming = 5)

        processor.check(season2)

        assertThat(queued()).containsExactly(2 to 1)
    }

    @Test
    fun shouldNotQueueWhatIsQueuedOrDownloadingAlready() {
        subscriptionService.add(season2)
        episodes(aired = 4, upcoming = 6)
        inLibrary(1)
        queueService.add(season2.toMediaItem().copy(episode = 2))
        every { transferService.getAll() } returns listOf(
            Transfer(hosterName = "Dobi.S02E03.1080p.WEB.h264-GRP", remoteMediaId = "{tvdb-1}", transferStatus = TransferStatus.UPLOADING_TO_DRIVE, season = 2),
            // of another series
            Transfer(hosterName = "Other.S02E04.1080p.WEB.h264-GRP", remoteMediaId = "{tvdb-2}", transferStatus = TransferStatus.UPLOADING_TO_DRIVE, season = 2),
        )

        val result = processor.check(season2)

        assertThat((result as CheckResult.Checked).queued).isEqualTo(1)
        assertThat(queued()).containsExactly(2 to 2, 2 to 4)
    }

    @Test
    fun shouldQueueNothingWhileTheSeasonIsQueued() {
        subscriptionService.add(season2)
        episodes(aired = 4)
        inLibrary(1)
        queueService.add(season2.toMediaItem())

        processor.check(season2)

        assertThat(queued()).containsExactly(2 to null)
    }

    @Test
    fun shouldQueueAnEpisodeAgainWhichTheQueueDidNotFind() {
        subscriptionService.add(season2)
        episodes(aired = 2, upcoming = 3)
        inLibrary(1)
        processor.check(season2)
        // no torrent of it yet, the queue removed it
        queueService.remove(season2.toMediaItem().copy(episode = 2))

        processor.check(season2)

        assertThat(queued()).containsExactly(2 to 2)
    }

    @Test
    fun shouldEndTheSubscriptionWhenTheSeasonIsComplete() {
        subscriptionService.add(season2)
        episodes(aired = 3, laterSeason = true)
        inLibrary(1, 2, 3)

        val result = processor.check(season2)

        assertThat(result).isInstanceOf(CheckResult.Ended::class.java)
        assertThat(subscriptionService.getAll()).isEmpty()
        assertThat(queued()).isEmpty()
    }

    @Test
    fun shouldKeepTheSubscriptionIfTmdbOrTvdbCanNotTellTheEpisodes() {
        subscriptionService.add(season2)
        every { mediaProxyService.episodeTable("{tvdb-1}") } returns null

        assertThat(processor.check(season2)).isEqualTo(CheckResult.Unknown)
        assertThat(subscriptionService.getAll()).containsExactly(season2)
    }

    @Test
    fun shouldNotCheckBeforeTheLibraryIsRead() {
        subscriptionService.add(season2)
        episodes(aired = 3)
        every { libraryIndex.isFilled } returns false

        // every episode would look missing
        processor.checkAll()
        assertThat(processor.check(season2)).isEqualTo(CheckResult.LibraryNotReady)

        assertThat(queued()).isEmpty()
        verify(exactly = 0) { mediaProxyService.episodeTable(any()) }
    }

    @Test
    fun shouldCheckTheOthersIfOneFails() {
        val other = Subscription.of(MediaItem("Other", null, 2020, MediaType.Series, "{tvdb-2}", season = 1), now)!!
        subscriptionService.add(season2)
        subscriptionService.add(other)
        every { mediaProxyService.episodeTable("{tvdb-1}") } throws IllegalStateException("broken")
        every { mediaProxyService.episodeTable("{tvdb-2}") } returns listOf(EpisodeNumbers(1, 1, null, today), EpisodeNumbers(1, 2, null, today.plusDays(7)))

        processor.checkAll()

        assertThat(queueService.getQueue().map { it.id to it.episode }).containsExactly("{tvdb-2}" to 1)
    }
}
