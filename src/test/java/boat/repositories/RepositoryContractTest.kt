package boat.repositories

import boat.reencode.AudioStream
import boat.reencode.MediaStreams
import boat.reencode.ProbeCache
import boat.reencode.SubtitleStream
import boat.subtitles.SubtitleLookupCache
import boat.subtitles.SubtitleMatch
import boat.hoster.HosterCounts
import boat.hoster.HosterEvent
import boat.hoster.MongoHosterStatistics
import boat.media.MediaCache
import boat.media.MediaCacheKey
import boat.media.MediaItem
import boat.media.MediaType
import boat.queue.QueueService
import boat.queue.QueueEntry
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.transfer.TransferType
import boat.security.User
import boat.transfer.TransferService
import com.mongodb.client.MongoClient
import org.assertj.core.api.Assertions.assertThat
import org.bson.Document
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory
import java.time.Duration
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import boat.queue.QueueRepository
import boat.security.UserRepository
import boat.transfer.TransferRepository
import boat.releases.QualityLevel
import boat.savings.LastSavingsOptions
import boat.savings.LastSavingsOptionsRepository
import boat.savings.MongoSavingsStore
import boat.savings.SavingsOptions
import boat.savings.SavingsRecord
import boat.savings.SavingsRepository
import boat.savings.Suggestion
import boat.search.FakeReleaseRepository
import boat.search.StoredFakeReleases
import boat.subtitles.MongoSpokenLanguageStore
import boat.subtitles.MongoSubtitleDownloadStore
import boat.subtitles.MongoSubtitleFitStore
import boat.subtitles.MongoSubtitleEmbedStore
import boat.subtitles.MongoSubtitleFlowStore
import boat.subtitles.SubtitleFlowRecord
import boat.subtitles.MongoTranscriptionStore
import boat.subtitles.SpokenLanguageRecord
import boat.subtitles.SubtitleEmbedRecord
import boat.subtitles.SubtitleFitRecord
import boat.subtitles.TranscriptionService
import boat.subtitles.TranscriptionState
import boat.subtitles.SubtitleDownloadQueue

/**
 * What boat stores in MongoDB and asks it for, through the repositories and the services on top of them. Runs against
 * a real MongoDB ([MongoDbRepositoryTest]) and against the server in the JVM the Spring tests use
 * ([InMemoryMongoRepositoryTest]), so that one is known to answer like the real one.
 */
internal abstract class RepositoryContractTest {

    abstract fun client(): MongoClient

    private lateinit var template: MongoTemplate
    private lateinit var queueRepository: QueueRepository
    private lateinit var transferRepository: TransferRepository
    private lateinit var userRepository: UserRepository
    private lateinit var fakeReleaseRepository: FakeReleaseRepository

    @BeforeEach
    fun emptyDatabase() {
        template = MongoTemplate(client(), "boat-repository-test")
        template.db.drop()
        val factory = MongoRepositoryFactory(template)
        queueRepository = factory.getRepository(QueueRepository::class.java)
        transferRepository = factory.getRepository(TransferRepository::class.java)
        userRepository = factory.getRepository(UserRepository::class.java)
        fakeReleaseRepository = factory.getRepository(FakeReleaseRepository::class.java)
    }

    // MongoDB keeps milliseconds
    private fun now() = Instant.now().truncatedTo(ChronoUnit.MILLIS)

    private fun savingsStore() = MongoRepositoryFactory(template).let {
        MongoSavingsStore(it.getRepository(SavingsRepository::class.java), it.getRepository(LastSavingsOptionsRepository::class.java))
    }

    @Test
    fun shouldKeepTheLastOptionsOfTheSearchForSmallerVersions() {
        val store = savingsStore()
        assertThat(store.lastOptions()).isNull()
        val options = SavingsOptions(movies = false, series = true, 2160, 720, QualityLevel.ANY, 50, 25)

        store.saveLastOptions(SavingsOptions())
        store.saveLastOptions(options)

        assertThat(store.lastOptions()).isEqualTo(options)
        assertThat(template.count(Query(), LastSavingsOptions::class.java)).isEqualTo(1)
    }

    @Test
    fun shouldPrioritizeATransferWithoutChangingWhenItWasUpdated() {
        val service = TransferService(transferRepository, template)
        val transfer = Transfer(id = "t-1", hosterName = "Daca").also(service::save)
        val stale = service.getById("t-1")!!

        assertThat(service.setPrioritized("t-1", true)).isTrue
        assertThat(service.setPrioritized("missing", true)).isFalse

        val stored = service.getById("t-1")!!
        assertThat(stored.prioritized).isTrue
        assertThat(stored.updated).isEqualTo(transfer.updated.truncatedTo(ChronoUnit.MILLIS))
        // one read before must not undo it
        assertThrows(OptimisticLockingFailureException::class.java) { service.save(stale) }
        service.save(stored)
        assertThat(service.getById("t-1")!!.prioritized).isTrue
        // saved before there was a priority
        template.updateFirst(Query(), Update().unset("prioritized"), Transfer::class.java)
        assertThat(service.getById("t-1")!!.prioritized).isFalse
    }

    @Test
    fun shouldKeepWhatTheSearchForSmallerVersionsFound() {
        val store = savingsStore()
        val record = SavingsRecord(
            "series-tvdb-1-S2", "{tvdb-1}", "Dobi", null, 2, "Series-Shows/D/Dobi {tvdb-1}/Season 2", 50_000_000_000, "8 episodes", "1080-1080-BALANCED-30", 1080,
            listOf(Suggestion("Dobi.S02.1080p.x265", "magnet:?xt=urn:btih:" + "a".repeat(40), 9_000_000_000, 41_000_000_000, 1080, 80, listOf(1, 2), isPack = true)),
            checkedAt = now(),
        )

        store.save(record)
        store.save(record.copy(requested = listOf("a".repeat(40)), hidden = true))
        store.save(record.copy(id = "movie-tmdb-5", season = null, suggestions = emptyList()))

        assertThat(store.find(record.id)).isEqualTo(record.copy(requested = listOf("a".repeat(40)), hidden = true))
        assertThat(store.all()).hasSize(2)
        // saved before a title could be hidden
        template.updateFirst(Query(), Update().unset("hidden"), SavingsRecord::class.java)
        assertThat(store.find(record.id)!!.hidden).isFalse
        store.delete(listOf(record.id))
        assertThat(store.all().map { it.id }).containsExactly("movie-tmdb-5")
    }

    @Test
    fun shouldCountPerHoster() {
        val statistics = MongoHosterStatistics(template)
        assertThat(statistics.all()).isEmpty()

        repeat(2) { statistics.count("Torbox", HosterEvent.ADDED, takenOver = false) }
        statistics.count("Torbox", HosterEvent.STALLED, takenOver = false)
        statistics.count("Alldebrid", HosterEvent.ADDED, takenOver = true)
        statistics.count("Alldebrid", HosterEvent.FINISHED, takenOver = true)
        statistics.count("Alldebrid", HosterEvent.FAILED, takenOver = true)

        assertThat(statistics.all()).containsExactly(
            HosterCounts("Alldebrid", added = 1, finished = 1, failed = 1, takenOver = 1, takenOverFinished = 1),
            HosterCounts("Torbox", added = 2, stalled = 1),
        )
    }

    @Test
    fun shouldReadATransferSavedBeforeItsHosterCouldChange() {
        val transfer = Transfer(id = "t-1", source = "Torbox", triedHosters = listOf("Premiumize"), cachedAtHoster = true, progressedAt = now(), updated = now())
        transferRepository.save(transfer)
        assertThat(transferRepository.findById("t-1").get()).isEqualTo(transfer.copy(version = 0))

        val collection = template.getCollection(template.getCollectionName(Transfer::class.java))
        collection.updateOne(Document("_id", "t-1"), Document("\$unset", Document(mapOf("triedHosters" to "", "cachedAtHoster" to "", "progressedAt" to ""))))
        val older = transferRepository.findById("t-1").get()
        assertThat(older.triedHosters).isEmpty()
        assertThat(older.cachedAtHoster).isFalse()
        assertThat(older.progressedAt).isNull()
    }

    @Test
    fun shouldKeepTheFakesByTheirInfoHash() {
        val fakes = StoredFakeReleases(fakeReleaseRepository)
        fakes.markFake("ABCDEF0123456789ABCDEF0123456789ABCDEF01", "Kolu.Pabi.S01E02", "no video in the files: a.exe")
        fakes.markFake("abcdef0123456789abcdef0123456789abcdef01", "Kolu.Pabi.S01E02", "no video in the files: a.exe")

        assertThat(fakes.fakesOf(listOf("abcdef0123456789abcdef0123456789abcdef01", "0".repeat(40))))
            .containsExactly("abcdef0123456789abcdef0123456789abcdef01")
        assertThat(fakes.fakesOf(emptyList())).isEmpty()
        assertThat(fakeReleaseRepository.count()).isEqualTo(1)
        assertThat(fakes.all().map { it.name }).containsExactly("Kolu.Pabi.S01E02")

        assertThat(fakes.unmark("ABCDEF0123456789ABCDEF0123456789ABCDEF01")).isTrue()
        assertThat(fakes.unmark("abcdef0123456789abcdef0123456789abcdef01")).isFalse()
        assertThat(fakes.all()).isEmpty()
    }

    @Test
    fun shouldKeepTheSubtitleDownloadQueueAcrossARestart() {
        val store = MongoSubtitleDownloadStore(template)
        fun item(episode: Int) = SubtitleDownloadQueue.Item("Series-Shows/D/Dobi/Dobi.S01E0$episode.mkv", "en", episode.toLong(), false, sync = episode == 3)
        SubtitleDownloadQueue(store).apply {
            add(listOf(item(1), item(2), item(3), item(4)))
            done(item(1), "Dobi.S01E01.en.srt", now())
            rejected(item(3), "fits only 12 % after syncing", 0.12, now())
            requeue(item(2))
            drop(item(4))
            paused = true
            resumeAt = Instant.parse("2026-12-21T06:01:00Z")
        }

        val queue = SubtitleDownloadQueue(store)

        assertThat(queue.next()).isEqualTo(item(2))
        assertThat(queue.size).isEqualTo(1)
        assertThat(queue.downloadedCount).isEqualTo(1)
        assertThat(queue.downloaded(item(3).relativePath).single().fit).isEqualTo(0.12)
        assertThat(queue.paused).isTrue()
        assertThat(queue.resumeAt).isEqualTo(Instant.parse("2026-12-21T06:01:00Z"))
        queue.clear()
        assertThat(SubtitleDownloadQueue(store).size).isZero()
        assertThat(template.getCollection("subtitle_downloads").countDocuments()).isEqualTo(2)

        // a subtitle of another provider has no file id of OpenSubtitles
        val other = SubtitleDownloadQueue.Item("Series-Shows/D/Dobi/Dobi.S01E05.mkv", "de", null, false, provider = "subvault", url = "https://api.subvault.tv/subtitles/download/a")
        SubtitleDownloadQueue(store).add(listOf(other))
        assertThat(SubtitleDownloadQueue(store).next()).isEqualTo(other)
    }

    @Test
    fun shouldKeepWhatFfprobeReadAcrossARestart() {
        val streams = MediaStreams("hevc", 1920, 1080, 8_000_000_000, listOf(AudioStream("dts", 6, null, "eng", "DTS-HD MA")), 60.0,
            containerBitrate = 9, subtitles = listOf(SubtitleStream("subrip", null, forced = true)))
        val modified = 1_766_232_000_000
        ProbeCache(ProbeCache.store(template)).apply {
            put("Movies/K/Kebi \$1 (2001).mkv", 5_000_000_000, modified, streams)
            put("Movies/D/Dobi.mkv", 1, 2, streams.copy(audio = emptyList(), subtitles = emptyList()))
            put("Movies/D/Dobi.mkv", 1, 3, streams.copy(audio = emptyList(), subtitles = emptyList()))
            save()
        }
        template.getCollection(ProbeCache.COLLECTION).insertOne(Document("_id", "old.mkv").append("version", 1).append("value", Document()))

        val restarted = ProbeCache(ProbeCache.store(template))

        assertThat(restarted.size).isEqualTo(2)
        assertThat(restarted.get("Movies/K/Kebi \$1 (2001).mkv", 5_000_000_000, modified)).isEqualTo(streams)
        assertThat(restarted.get("Movies/D/Dobi.mkv", 1, 3)!!.subtitles).isEmpty()
        restarted.retainOnly(listOf("Movies"), setOf("Movies/D/Dobi.mkv"))
        restarted.save()
        assertThat(template.getCollection(ProbeCache.COLLECTION).find().map { it.getString("_id") }.toList()).containsExactly("Movies/D/Dobi.mkv")
    }

    @Test
    fun shouldKeepTheMediaLookupsAcrossARestart() {
        val store = MediaCache.store(template)
        val item = MediaItem("Dobi", "Dobi", 2017, MediaType.Series, "{tvdb-1}").apply { aliases = listOf("Kebi"); originalLanguage = "ja" }
        val key = MediaCacheKey.Search("Dobi: \$1.\"x\"")
        MediaCache(store).apply {
            put(key, listOf(item))
            put(MediaCacheKey.Search("Nothing"), emptyList())
            save()
        }

        val restarted = MediaCache(store)

        assertThat(restarted.size).isEqualTo(2)
        val read = restarted.itemsWithId("{tvdb-1}").single()
        assertThat(read).isEqualTo(item)
        assertThat(read.aliases).containsExactly("Kebi")
        assertThat(read.originalLanguage).isEqualTo("ja")
        assertThat(restarted.clear()).isEqualTo(2)
        assertThat(MediaCache(store).size).isZero()
    }

    @Test
    fun shouldKeepTheSubtitleLookupsAcrossARestart() {
        val store = SubtitleLookupCache.store(template)
        val match = SubtitleMatch("en", "Kebi.2001", false, false, 1, true, 7_000_000_000, null)
        val found = SubtitleLookupCache.Lookup(100, 200, "8e245d9679d31e12", listOf("en", "de"), 1_766_232_000_000, listOf(match),
            providers = listOf("subvault"), earlier = mapOf("de" to SubtitleLookupCache.Answer(5, null)))
        val nothing = SubtitleLookupCache.Lookup(100, 200, null, listOf("en"), 5, emptyList(), providers = emptyList())
        SubtitleLookupCache(store).apply {
            put("a.mkv", found)
            put("b.mkv", nothing)
            save()
            follow("a.mkv", 100, "c.mkv", 101, 201, "h")
            save()
        }

        val restarted = SubtitleLookupCache(store)

        assertThat(restarted.get("a.mkv")).isNull()
        assertThat(restarted.get("b.mkv")).isEqualTo(nothing)
        assertThat(restarted.get("c.mkv")).isEqualTo(found.copy(size = 101, modified = 201, hash = "h"))
    }

    @Test
    fun shouldKeepTheCheckedSubtitles() {
        val store = MongoSubtitleFitStore(template)
        val waiting = SubtitleFitRecord("Movies/K/Kebi.en.srt", "Movies/K/Kebi.mkv", queuedAt = 1)
        val other = SubtitleFitRecord("Movies/K/Kebi.de.srt", "Movies/K/Kebi.mkv", queuedAt = 2)
        store.save(listOf(waiting, other))
        val checked = waiting.copy(queuedAt = null, at = 5, fit = 0.8, offsetSeconds = -2.4, scale = 1.001, subtitleSize = 10, videoSize = 20)

        store.save(listOf(checked))
        store.delete(listOf(other.id))
        store.save(emptyList())
        store.delete(emptyList())

        assertThat(store.records()).containsExactly(checked)
    }

    @Test
    fun shouldKeepTheTranscriptionQueueAcrossARestart() {
        val store = MongoTranscriptionStore(template)
        val clock = Instant.parse("2026-12-21T10:00:00Z")
        val first = TranscriptionService(store, { File("/") }, { true }, { clock })
        first.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv", "Movies/Dobi/Dobi.mkv"))
        val claim = first.claim("whisper/pc")!!
        first.fail(first.claim("whisper/pc")!!.id, "whisper/pc", "no audio")

        val restarted = TranscriptionService(store, { File("/") }, { true }, { clock })

        assertThat(restarted.working().single().id).isEqualTo(claim.id)
        assertThat(restarted.working().single().client).isEqualTo("whisper/pc")
        assertThat(restarted.status("Movies/Arapef/Arapef.mkv")!!.state).isEqualTo(TranscriptionState.QUEUED)
        assertThat(restarted.status("Movies/Arapef/Arapef.mkv")!!.error).isEqualTo("no audio")
        assertThat(restarted.count(TranscriptionState.QUEUED)).isEqualTo(2)
        restarted.clear()
        assertThat(template.getCollection("transcriptions").countDocuments()).isEqualTo(1)
    }

    @Test
    fun shouldKeepTheLanguagesHeardInTheVideos() {
        val record = SpokenLanguageRecord("de5b6c81061e89f8", "ja", "0000000000020000", 131_072, "small")
        MongoSpokenLanguageStore(template).save(record)
        MongoSpokenLanguageStore(template).save(record)

        assertThat(MongoSpokenLanguageStore(template).records()).containsExactly(record)
    }

    @Test
    fun shouldKeepTheSubtitlesToBePutIntoTheVideos() {
        val store = MongoSubtitleEmbedStore(template)
        val record = SubtitleEmbedRecord("Movies/Kebi/Kebi.ja.srt", "Movies/Kebi/Kebi.mkv", "Kebi.ja.srt", "ja", 1)
        store.save(record)
        val changed = record.copy(problem = "no space", isWritten = false, newHash = "8e245d9679d31e12", isEmbedded = true)
        store.save(changed)
        assertThat(store.records()).containsExactly(changed)

        store.delete(record.id)
        store.delete(record.id)
        assertThat(store.records()).isEmpty()
    }

    @Test
    fun shouldKeepTheRunOfTheMissingSubtitles() {
        val store = MongoSubtitleFlowStore(template)
        assertThat(store.unfinished()).isNull()
        store.save(SubtitleFlowRecord(startedAt = 1))
        store.save(SubtitleFlowRecord(startedAt = 1, restarts = 1))
        assertThat(store.unfinished()).isEqualTo(SubtitleFlowRecord(startedAt = 1, restarts = 1))

        store.delete()
        store.delete()
        assertThat(store.unfinished()).isNull()
    }

    @Test
    fun shouldListTheQueueInTheOrderOfItsSequence() {
        queueRepository.save(QueueEntry.of(MediaItem("Third"), 30))
        queueRepository.save(QueueEntry.of(MediaItem("First"), 10))
        queueRepository.save(QueueEntry.of(MediaItem("Second"), 20))

        assertThat(queueRepository.findAllByOrderBySequenceAsc().map { it.title }).containsExactly("First", "Second", "Third")
    }

    @Test
    fun shouldKeepTheQueueFirstInFirstOut() {
        val queue = QueueService(queueRepository)
        val series = MediaItem("The Osugol", year = 2020, type = MediaType.Series, id = "{tvdb-1}", season = 2, episode = 3)

        queue.add(MediaItem("Another Osugol", year = 2021, type = MediaType.Movie))
        queue.add(series)
        queue.add(MediaItem("Another Osugol", year = 2021, type = MediaType.Movie))

        assertThat(queue.getQueue()).containsExactly(MediaItem("Another Osugol", year = 2021, type = MediaType.Movie), series)
        queue.remove(series)
        assertThat(queue.getQueue().map { it.title }).containsExactly("Another Osugol")
        assertThat(queue.clear()).isEqualTo(1)
        assertThat(queue.getQueue()).isEmpty()
    }

    @Test
    fun shouldMoveAQueueEntryToItsCurrentId() {
        queueRepository.save(QueueEntry.of(MediaItem("The Osugol", year = 2020), 5).copy(id = "older id"))

        QueueService(queueRepository).updateIds()

        assertThat(queueRepository.findAll().map { it.id to it.sequence }).containsExactly("The Osugol (2020)" to 5L)
    }

    @Test
    fun shouldKeepAllFieldsOfATransfer() {
        val transfer = Transfer(
            id = "t1", hosterName = "The.Osugol.2020.1080p", mediaTitle = "The Osugol", remoteId = "remote-1", remoteMediaId = "{tmdb-8}",
            mediaType = MediaType.Movie, source = "Premiumize", uri = "magnet:?xt=urn:btih:abc",
            transferStatus = TransferStatus.UPLOADING_TO_DRIVE, transferType = TransferType.TORRENT, progressInPercentage = 0.42,
            sizeInBytes = 2_147_483_648, feedbackMessage = "uploading", eta = Duration.ofMinutes(3).plusSeconds(5),
            speedBytesPerSecond = 1_048_576, failedUploadsToDrive = 1, failedAddsToHoster = 2, season = 3,
        )

        TransferService(transferRepository, template).save(transfer)

        val stored = transferRepository.findById("t1").orElseThrow()
        assertThat(stored).usingRecursiveComparison().ignoringFields("updated").isEqualTo(transfer)
        assertThat(stored.updated).isEqualTo(transfer.updated.truncatedTo(ChronoUnit.MILLIS))
        // the name is saved too, an older version of boat only reads that
        assertThat(template.getCollection("transfer").find(Document("_id", "t1")).first()!!.getString("name"))
            .isEqualTo("The Osugol | The.Osugol.2020.1080p")
    }

    @Test
    fun shouldNotOverwriteATransferWhichChangedSinceItWasRead() {
        val service = TransferService(transferRepository, template)
        service.save(Transfer(id = "t1", hosterName = "The Osugol", transferStatus = TransferStatus.ADDED))
        val first = service.getById("t1")!!
        val second = service.getById("t1")!!

        first.transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER
        service.save(first)
        second.transferStatus = TransferStatus.ERROR

        assertThrows(OptimisticLockingFailureException::class.java) { service.save(second) }
        assertThat(service.getById("t1")!!.transferStatus).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        assertThat(service.getById("t1")!!.version).isEqualTo(1L)
    }

    @Test
    fun shouldNotBringBackADeletedTransfer() {
        val service = TransferService(transferRepository, template)
        service.save(Transfer(id = "t1", hosterName = "The Osugol"))
        val stale = service.getById("t1")!!
        service.delete(stale)

        assertThrows(OptimisticLockingFailureException::class.java) { service.save(stale) }
        assertThat(service.getAll()).isEmpty()
    }

    @Test
    fun shouldKeepWhenATransferWentWrong() {
        val service = TransferService(transferRepository, template)
        val transfer = Transfer(id = "t1", hosterName = "The Osugol", transferStatus = TransferStatus.ERROR)

        service.save(transfer)
        val errorSince = service.getById("t1")!!.errorSince
        assertThat(errorSince).isNotNull()
        service.save(service.getById("t1")!!.apply { feedbackMessage = "still wrong" })
        assertThat(service.getById("t1")!!.errorSince).isEqualTo(errorSince)
        service.save(service.getById("t1")!!.apply { transferStatus = TransferStatus.ADDED })
        assertThat(service.getById("t1")!!.errorSince).isNull()
    }

    @Test
    fun shouldSplitTheNamesOfTransfersSavedBeforeTheyHadAMediaTitleAndAHosterName() {
        val transfers = template.getCollection("transfer")
        transfers.insertOne(Document(mapOf("_id" to "title", "name" to "The Osugol | The.Osugol.2020.1080p", "remoteMediaId" to "{tmdb-8}", "transferStatus" to "ADDED", "version" to 0L)))
        transfers.insertOne(Document(mapOf("_id" to "plain", "name" to "Some | Release", "transferStatus" to "ADDED", "version" to 0L)))
        val service = TransferService(transferRepository, template)
        service.save(Transfer(id = "new", hosterName = "Another.Osugol", mediaTitle = "Another Osugol", remoteMediaId = "{tmdb-9}"))

        service.splitNamesOfOlderTransfers()
        service.splitNamesOfOlderTransfers()

        assertThat(service.getById("title")!!).extracting({ it.mediaTitle }, { it.hosterName }, { it.name })
            .containsExactly("The Osugol", "The.Osugol.2020.1080p", "The Osugol | The.Osugol.2020.1080p")
        // only a transfer downloaded for a title has one in its name
        assertThat(service.getById("plain")!!).extracting({ it.mediaTitle }, { it.hosterName }).containsExactly(null, "Some | Release")
        assertThat(service.getById("new")!!).extracting({ it.mediaTitle }, { it.hosterName }).containsExactly("Another Osugol", "Another.Osugol")
        // the name stays for an older version of boat
        assertThat(transfers.find(Document("_id", "title")).first()!!.getString("name")).isEqualTo("The Osugol | The.Osugol.2020.1080p")
    }

    @Test
    fun shouldGiveTransfersWithoutVersionTheirFirstOne() {
        template.getCollection("transfer").insertOne(Document(mapOf("_id" to "old", "name" to "The Osugol", "transferStatus" to "ADDED")))
        val service = TransferService(transferRepository, template)
        service.save(Transfer(id = "new", hosterName = "Another Osugol"))
        service.save(service.getById("new")!!)

        service.addVersionToOlderTransfers()

        assertThat(service.getById("old")!!.version).isEqualTo(0L)
        assertThat(service.getById("new")!!.version).isEqualTo(1L)
        service.save(service.getById("old")!!)
        assertThat(service.getAll()).hasSize(2)
    }

    @Test
    fun shouldReadWhatWasSavedBeforeTheClassesMovedToOtherPackages() {
        transferRepository.save(Transfer(id = "t1", hosterName = "The Osugol"))
        queueRepository.save(QueueEntry.of(MediaItem("The Osugol"), 10))
        userRepository.save(User(username = "osugol", password = "{bcrypt}hash"))
        // the documents keep the class they were saved with, the packages before A4
        mapOf("transfer" to "boat.model.Transfer", "queue" to "boat.model.QueueEntry", "user" to "boat.model.User").forEach { (collection, oldClass) ->
            template.getCollection(collection).updateMany(Document(), Document("\$set", Document("_class", oldClass)))
        }

        assertThat(transferRepository.findById("t1").get().hosterName).isEqualTo("The Osugol")
        assertThat(queueRepository.findAllByOrderBySequenceAsc().map { it.title }).containsExactly("The Osugol")
        assertThat(userRepository.findByUsername("osugol")).isNotNull
    }

    @Test
    fun shouldFindAUserByName() {
        userRepository.save(User(username = "osugol", password = "{bcrypt}hash", roles = listOf("USER", "ADMIN")))

        val user = userRepository.findByUsername("osugol")!!
        assertThat(user.id).isNotBlank()
        assertThat(user.roles).containsExactly("USER", "ADMIN")
        assertThat(userRepository.findByUsername("Osugol")).isNull()
        assertThat(userRepository.findByUsername("nobody")).isNull()
    }

    @Test
    fun shouldOnlySetTheLastLoginOfAUser() {
        val saved = userRepository.save(User(username = "osugol", password = "{bcrypt}old"))
        // changed meanwhile by someone else, e.g. a reset of the password
        userRepository.save(saved.copy(password = "{bcrypt}new"))
        val login = now()

        assertThat(userRepository.updateLastLoginByUsername("osugol", login)).isEqualTo(1)
        assertThat(userRepository.updateLastLoginByUsername("nobody", login)).isEqualTo(0)

        val user = userRepository.findByUsername("osugol")!!
        assertThat(user.lastLogin).isEqualTo(login)
        assertThat(user.password).isEqualTo("{bcrypt}new")
        assertThat(userRepository.count()).isEqualTo(1)
    }
}
