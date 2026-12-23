package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.releases.MediaExtensions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Downloads the subtitles the lookup ([SubtitleLookupService]) found by the hash of their video, so they were timed on
 * that very file, and writes them next to it ("Video.en.srt"), where Plex and VLC find them. An existing file is never
 * replaced. A subtitle found by id instead (timed on another release) is synced to the video with ffsubsync
 * ([SubtitleSync]) first and only kept when it then lies on the speech of the video (`SUBTITLE_SYNC_MIN_FIT_PERCENT`),
 * else the video is queued to be transcribed in that language ([TranscriptionService]).
 *
 * The account of OpenSubtitles may only download so many a day (VIP: 1000), so the [SubtitleDownloadQueue] is worked
 * through over days: when the downloads of today are used up it waits until OpenSubtitles renews them and then goes on
 * by itself ([resumeWhenDue]), also after a restart (the queue is kept in MongoDB). Stopping it keeps the queue. The
 * subtitles of the other [providers] have no daily limit and no account: they are fetched in the same run, also while
 * the ones of OpenSubtitles wait for the next day or for its account.
 */
@Service
class SubtitleDownloadService internal constructor(
    private val openSubtitles: OpenSubtitles,
    private val lookups: SubtitleLookupService,
    private val queue: SubtitleDownloadQueue,
    private val library: () -> File?,
    private val executor: Executor,
    private val clock: () -> Instant,
    private val sync: SubtitleSync = SubtitleSync(),
    private val minFit: () -> Double = { BoatSettings.DEFAULT_SUBTITLE_SYNC_MIN_FIT_PERCENT / 100.0 },
    private val providers: OtherSubtitleProviders = OtherSubtitleProviders(emptyList()),
    /** Called with the video and the language of a subtitle which didn't fit. */
    private val onRejected: (String, String) -> Unit = { _, _ -> },
    /** Whether a video waits to be transcribed in a language or is worked on, see [TranscriptionService.isUnderway]. */
    private val isTranscribed: (String, String) -> Boolean = { _, _ -> false },
    /** Called with the video, the subtitle file written next to it and its language. */
    private val onWritten: (String, String, String) -> Unit = { _, _, _ -> },
    /** Writes that file, see [SubtitleEmbedding.writing]. */
    private val writing: (String, String, String, () -> File?) -> File? = { _, _, _, write -> write() },
) {
    @Autowired
    constructor(
        openSubtitles: OpenSubtitles, lookups: SubtitleLookupService, settings: BoatSettings, sync: SubtitleSync, store: SubtitleDownloadStore,
        providers: OtherSubtitleProviders, transcriptions: TranscriptionService, embedding: SubtitleEmbedding,
    ) : this(
        openSubtitles,
        lookups,
        SubtitleDownloadQueue(store, SubtitleDownloadQueue.file(settings.cacheDir)),
        { settings.rcloneDir?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory } },
        Executor { Thread.ofVirtual().start(it) },
        Instant::now,
        sync,
        { settings.subtitleSyncMinFitPercent / 100.0 },
        providers,
        { relativePath, language -> transcriptions.enqueueRejected(mapOf(relativePath to listOf(language))) },
        transcriptions::isUnderway,
        embedding::written,
        embedding::writing,
    ) {
        embedding.onRecovered += { recovered(it.video, it.subtitle, it.language) }
        transcriptions.isToBeDownloaded = { path -> queue.any { it.relativePath == path } }
    }

    /** The subtitle was written before a restart, but it is still queued. */
    internal fun recovered(relativePath: String, fileName: String, language: String) {
        queue.next { it.relativePath == relativePath && it.language == language }?.let { queue.done(it, fileName, clock()) }
    }

    private val running = AtomicBoolean()
    private val downloadedThisRun = AtomicInteger()

    @Volatile
    private var login: OpenSubtitlesLogin? = null

    @Volatile
    private var remaining: Int? = null

    @Volatile
    private var lastProblem: String? = null

    /** What OpenSubtitles said is left today, null until the first download. */
    val remainingToday: Int? get() = remaining

    /** Why the last run ended early, null if it didn't. */
    val problem: String? get() = lastProblem

    /** Whether anything can be downloaded: from OpenSubtitles with its account, or from one of the other providers. */
    val canDownload: Boolean get() = openSubtitles.canDownload || providers.all.isNotEmpty()

    /** Whether the subtitles of OpenSubtitles can be downloaded: an api key, a user and a password. */
    val canDownloadFromOpenSubtitles: Boolean get() = openSubtitles.canDownload

    /** Whether [match] can be downloaded: OpenSubtitles with its account, another provider if it is turned on. */
    fun canFetch(match: SubtitleMatch): Boolean = match.downloadable &&
            (match.provider?.let { providers.named(it) != null } ?: openSubtitles.canDownload)
    val isRunning: Boolean get() = running.get()
    val queued: Int get() = queue.size
    val downloadedCount: Int get() = queue.downloadedCount
    val rejectedCount: Int get() = queue.rejectedCount

    /** Whether ffsubsync is installed, the subtitles found by id can only be used with it. */
    val canSync: Boolean get() = sync.isAvailable

    /** The fit a synced subtitle needs to be kept, 0..1. */
    val minimumFit: Double get() = minFit()
    val isPaused: Boolean get() = queue.paused
    val resumeAt: Instant? get() = queue.resumeAt
    val downloadedSinceStart: Int get() = downloadedThisRun.get()

    /** The videos with a subtitle which didn't fit after syncing, with the languages of those. */
    fun rejectedLanguages(): Map<String, List<String>> = queue.rejectedLanguages()

    fun downloaded(relativePath: String): List<SubtitleDownloadQueue.Downloaded> = queue.downloaded(relativePath)

    /** The next [limit] subtitles to download. */
    fun firstQueued(limit: Int): List<SubtitleDownloadQueue.Item> = queue.firstQueued(limit)

    /** The last [limit] subtitles downloaded or rejected after syncing, by the path of their video, the latest first. */
    fun lastDownloaded(limit: Int): List<Pair<String, SubtitleDownloadQueue.Downloaded>> = queue.lastDownloaded(limit)

    /** The languages queued for each video. */
    fun queuedLanguages(): Map<String, Set<String>> = queue.languages()

    fun isQueued(relativePath: String, language: String): Boolean = queue.isQueued(relativePath, language)

    /**
     * Queues the best hash match of each of the [videos] (paths below the library) in each of the [languages] and
     * starts. Only videos which were looked up have one. With [byId] (and ffsubsync installed) the best subtitle found by
     * id is queued for the languages without a hash match, to be synced. A language in which the video is being
     * transcribed is left out, one of the two subtitles would be for nothing. How many subtitles were added.
     */
    fun enqueue(videos: List<String>, languages: List<String>, byId: Boolean = false): Int {
        val root = library() ?: return 0
        val withSync = byId && canSync
        val items = videos.flatMap { relativePath ->
            val video = File(root, relativePath)
            val lookup = lookups.result(relativePath, video.length()) ?: return@flatMap emptyList()
            val matches = lookup.matches.filter(::canFetch)
            languages.filterNot { isTranscribed(relativePath, it) }.mapNotNull { language ->
                best(matches, language)?.let { item(relativePath, language, it) }
                    ?: if (withSync) bestById(matches, language, video.name)?.let { item(relativePath, language, it).copy(sync = true) } else null
            }
        }
        val added = queue.add(items)
        if (added > 0) {
            queue.paused = false
            start()
        }
        return added
    }

    private fun item(relativePath: String, language: String, match: SubtitleMatch) =
        SubtitleDownloadQueue.Item(relativePath, language, match.fileId, match.hearingImpaired, provider = match.provider, url = match.url)

    /** Goes on after a stop, at once unless it waits for the daily limit. */
    fun resume() {
        queue.paused = false
        lastProblem = null
        if (isDue()) start()
    }

    /** Stops after the subtitle being downloaded, the queue is kept. */
    fun pause() {
        queue.paused = true
    }

    fun clear() = queue.clear()

    /** Goes on with the queue when it is due: after the daily limit renewed, a break after failures, a restart. */
    @Scheduled(fixedDelay = 10 * 60 * 1000, initialDelay = 2 * 60 * 1000)
    fun resumeWhenDue() {
        if (queue.paused || queue.size == 0 || !isDue()) return
        start()
    }

    /**
     * Whether the queue may go on now: it waits for nothing, or only for the daily limit of OpenSubtitles while a
     * subtitle of another provider is queued.
     */
    private fun isDue(): Boolean {
        if (queue.resumeAt?.isAfter(clock()) != true) return true
        return queue.onlyOpenSubtitlesWaits && queue.any { item -> item.provider?.let { providers.named(it) != null } == true }
    }

    @Synchronized
    private fun start(): Boolean {
        if (queue.paused || queue.size == 0 || !canDownload || !isDue()) return false
        if (!running.compareAndSet(false, true)) return false
        executor.execute {
            try {
                lastProblem = run()
            } catch (e: Exception) {
                logger.error("the subtitle download failed", e)
                lastProblem = "the subtitle download failed: ${e.message}"
                queue.resumeAt = clock().plus(BREAK_AFTER_FAILURES)
                queue.onlyOpenSubtitlesWaits = false
            } finally {
                running.set(false)
            }
        }
        return true
    }

    /**
     * Works through the queue until it is empty, stopped, or only subtitles of OpenSubtitles are left while it can't
     * download (the daily limit, its account). Why it ended early, if it did.
     */
    private fun run(): String? {
        val root = library() ?: return pauseWith("RCLONEDIR is not a local folder")
        // the subtitles of the other providers go on while OpenSubtitles waits for the next day, which stays as it is
        val waitingUntil = queue.resumeAt?.takeIf { it.isAfter(clock()) && queue.onlyOpenSubtitlesWaits }
        queue.resumeAt = null
        queue.onlyOpenSubtitlesWaits = false
        var failedInARow = 0
        var loggedInAgain = false
        // once set the subtitles of OpenSubtitles are left for the others, it is called at the end if some are left
        var openSubtitlesEnded: (() -> String?)? = when {
            !openSubtitles.canDownload -> { -> "the subtitles of OpenSubtitles wait for OPENSUBTITLES_APIKEY, OPENSUBTITLES_USER and OPENSUBTITLES_PASSWORD" }
            waitingUntil != null -> { -> waitUntil(waitingUntil); null }
            else -> null
        }
        // the providers which asked for a break (a daily limit), with why
        val resting = mutableMapOf<String, String>()
        fun eligible(item: SubtitleDownloadQueue.Item) =
            item.provider?.let { providers.named(it) != null && it !in resting } ?: (openSubtitlesEnded == null)
        while (!queue.paused) {
            val item = queue.next(::eligible) ?: break
            val video = File(root, item.relativePath)
            if (!video.isFile) {
                // an avi which became a mkv with its first subtitle
                val current = SubtitleEmbedder.current(video)
                if (current.isFile) queue.move(item, current.relativeTo(root).path) else queue.drop(item)
                continue
            }
            existing(video, item.language)?.let { queue.done(item, it.name, clock()); continue }
            // checked before the download is asked for, which is counted
            if (item.sync && !sync.isAvailable) return pauseWith("ffsubsync is not installed, the subtitles found by id can't be synced")
            val provider = item.provider?.let { providers.named(it) }
            if (provider != null) {
                when (val fetched = item.url?.let(provider::fetch) ?: Fetched.Gone) {
                    is Fetched.File -> {
                        keep(video, item, fetched.bytes, fetched.fileName)?.let { return pauseWith(it) }
                        failedInARow = 0
                    }
                    Fetched.Gone -> queue.drop(item)
                    is Fetched.LimitReached -> {
                        logger.info("subtitle download: {} wants a break, its subtitles wait: {}", provider.name, fetched.reason)
                        resting[provider.name] = fetched.reason
                    }
                    is Fetched.Failed -> {
                        logger.warn("the subtitle of {} couldn't be fetched from {}: {}", item.relativePath, provider.name, fetched.reason)
                        queue.requeue(item)
                        if (++failedInARow >= MAX_FAILED_IN_A_ROW) return breakWith("${provider.name} failed $MAX_FAILED_IN_A_ROW times in a row (${fetched.reason})")
                    }
                }
                continue
            }
            val fileId = item.fileId
            if (fileId == null) { queue.drop(item); continue }
            val session = login?.takeIf { Duration.between(it.loggedInAt, clock()) < SESSION_RENEWAL } ?: when (val result = logIn()) {
                is LoginResult.LoggedIn -> result.login
                is LoginResult.Refused -> { openSubtitlesEnded = { pauseWith(result.reason) }; continue }
                is LoginResult.Failed -> { openSubtitlesEnded = { breakWith(result.reason) }; continue }
            }
            when (val link = openSubtitles.downloadLink(fileId, session)) {
                is DownloadLink.Link -> {
                    link.resetAt?.let { queue.resetAt = it }
                    remaining = link.remaining
                    // the download is counted already, the file is fetched again rather than asking for it again
                    val bytes = (1..FETCH_ATTEMPTS).firstNotNullOfOrNull { openSubtitles.fetchFile(link) }
                    if (bytes == null) {
                        // each download asked for is counted, so it isn't asked for again and again while the files can't be fetched
                        queue.requeue(item)
                        return breakWith("the subtitle file of ${item.relativePath} couldn't be fetched")
                    }
                    keep(video, item, bytes, link.fileName)?.let { return pauseWith(it) }
                    failedInARow = 0
                    if (link.remaining != null && link.remaining <= 0) openSubtitlesEnded = ::waitForTheNextDay
                }
                DownloadLink.LimitReached -> openSubtitlesEnded = ::waitForTheNextDay
                DownloadLink.LoggedOut -> {
                    login = null
                    if (loggedInAgain) openSubtitlesEnded = { pauseWith("OpenSubtitles doesn't take the login, check OPENSUBTITLES_USER and OPENSUBTITLES_PASSWORD") }
                    loggedInAgain = true
                }
                is DownloadLink.Gone -> queue.drop(item)
                is DownloadLink.Failed -> {
                    logger.warn("the subtitle of {} couldn't be downloaded: {}", item.relativePath, link.reason)
                    // the others go first, a subtitle which always fails doesn't hold up the queue
                    queue.requeue(item)
                    if (++failedInARow >= MAX_FAILED_IN_A_ROW) return breakWith("OpenSubtitles failed $MAX_FAILED_IN_A_ROW times in a row (${link.reason})")
                }
            }
        }
        logger.info("subtitle download: {} downloaded, {} queued{}", downloadedThisRun.get(), queue.size, if (queue.paused) ", stopped" else "")
        if (queue.paused) return null
        val ended = openSubtitlesEnded
        val problem = if (ended != null && queue.any { it.provider == null }) ended() else null
        if (resting.isNotEmpty() && queue.any { it.provider in resting }) return breakWith(resting.values.joinToString("; "))
        return problem
    }

    /**
     * Writes the subtitle [bytes] next to the [video], synced first if it was found by id ([syncAndWrite]). A problem
     * only the admin can fix, if there is one.
     */
    private fun keep(video: File, item: SubtitleDownloadQueue.Item, bytes: ByteArray, fileName: String?): String? {
        if (item.sync) return syncAndWrite(video, item, bytes, fileName)
        val target = target(video, item, fileName)
        val written = writing(item.relativePath, target.name, item.language) { write(bytes, target) }
            ?: return "the subtitle couldn't be written next to ${item.relativePath}, is the library writable?"
        queue.done(item, written.name, clock())
        onWritten(item.relativePath, written.name, item.language)
        downloadedThisRun.incrementAndGet()
        return null
    }

    /**
     * Syncs the downloaded subtitle [bytes] to the [video] and writes it next to it if it then fits, else records it as
     * rejected. A problem only the admin can fix, if there is one.
     */
    private fun syncAndWrite(video: File, item: SubtitleDownloadQueue.Item, bytes: ByteArray, fileName: String?): String? {
        val work = Files.createTempDirectory("boat-subtitle-sync").toFile()
        try {
            val extension = fileName?.substringAfterLast('.', "")?.lowercase()?.takeIf { it in MediaExtensions.subtitle } ?: "srt"
            val input = File(work, "subtitle.$extension").apply { writeBytes(bytes) }
            val output = File(work, "synced.srt")
            when (val result = sync.sync(video, input, output)) {
                is SyncResult.Failed -> {
                    logger.warn("the subtitle of {} couldn't be synced: {}", item.relativePath, result.reason)
                    reject(item, result.reason, null)
                }
                is SyncResult.Synced -> if (result.fit < minFit()) {
                    logger.info("the subtitle of {} fits only {} % after syncing, it isn't kept", item.relativePath, percent(result.fit))
                    reject(item, "fits only ${percent(result.fit)} % after syncing", result.fit)
                } else {
                    val target = target(video, item, "synced.srt")
                    val written = writing(item.relativePath, target.name, item.language) { write(output.readBytes(), target) }
                        ?: return "the subtitle couldn't be written next to ${item.relativePath}, is the library writable?"
                    logger.info("synced the subtitle of {} by {} s, it fits {} %", item.relativePath, result.offsetSeconds, percent(result.fit))
                    queue.done(item, written.name, clock(), result.fit)
                    onWritten(item.relativePath, written.name, item.language)
                    downloadedThisRun.incrementAndGet()
                }
            }
            return null
        } finally {
            work.deleteRecursively()
        }
    }

    private fun reject(item: SubtitleDownloadQueue.Item, reason: String, fit: Double?) {
        // first the transcription: if boat is stopped in between the subtitle is tried again instead of forgotten
        onRejected(item.relativePath, item.language)
        queue.rejected(item, reason, fit, clock())
    }

    private fun logIn(): LoginResult {
        val result = openSubtitles.login()
        if (result is LoginResult.LoggedIn) {
            login = result.login
            logger.info("logged in to OpenSubtitles (VIP: {}, {} downloads a day)", result.login.vip, result.login.allowedDownloads)
        }
        return result
    }

    /** The downloads of today are used up: on when OpenSubtitles renews them, else in an hour. */
    private fun waitForTheNextDay(): String? {
        val now = clock()
        val resumeAt = queue.resetAt?.takeIf { it.isAfter(now) }?.plus(AFTER_RESET) ?: now.plus(BREAK_WITHOUT_RESET)
        waitUntil(resumeAt)
        remaining = 0
        logger.info("the subtitle downloads of today are used up, going on at {}", resumeAt)
        return null
    }

    /** Only the subtitles of OpenSubtitles wait until [resumeAt], for its daily limit. */
    private fun waitUntil(resumeAt: Instant) {
        queue.resumeAt = resumeAt
        queue.onlyOpenSubtitlesWaits = true
    }

    /** Something which may pass by itself: on again in a while. */
    private fun breakWith(reason: String): String {
        queue.resumeAt = clock().plus(BREAK_AFTER_FAILURES)
        queue.onlyOpenSubtitlesWaits = false
        logger.warn("subtitle download: {}, trying again in {}", reason, BREAK_AFTER_FAILURES)
        return reason
    }

    /** Something only the admin can fix: stopped until it is started again. */
    private fun pauseWith(reason: String): String {
        queue.paused = true
        logger.warn("subtitle download stopped: {}", reason)
        return reason
    }

    companion object {
        private val logger by LoggerDelegate()

        private const val MAX_FAILED_IN_A_ROW = 10
        private const val FETCH_ATTEMPTS = 3
        /** The session of OpenSubtitles is valid for 24 hours, it is renewed before. */
        private val SESSION_RENEWAL: Duration = Duration.ofHours(23)
        private val BREAK_AFTER_FAILURES: Duration = Duration.ofHours(1)
        private val BREAK_WITHOUT_RESET: Duration = Duration.ofHours(1)
        private val AFTER_RESET: Duration = Duration.ofMinutes(1)

        /**
         * The best of the hash [matches] in [language]: no forced ones, the ones without the sounds written out first,
         * then the one downloaded most. Null if there is none.
         */
        internal fun best(matches: List<SubtitleMatch>, language: String): SubtitleMatch? =
            matches.filter { it.hashMatch && it.language == language && !it.foreignPartsOnly && it.downloadable }
                .sortedWith(compareBy<SubtitleMatch> { it.hearingImpaired }.thenByDescending { it.downloadCount })
                .firstOrNull()

        fun percent(fit: Double): Int = Math.round(fit * 100).toInt()

        /** The best of the subtitles found by id in [language] for syncing to the video [videoName], see [SubtitleQueries.rankedById]. */
        internal fun bestById(matches: List<SubtitleMatch>, language: String, videoName: String): SubtitleMatch? =
            SubtitleQueries.rankedById(matches.filter { !it.hashMatch && it.language == language }, videoName).firstOrNull()

        /** "Video.en.srt" next to the video, "Video.en.sdh.srt" with the sounds written out; the format of [fileName] if it is a subtitle. */
        internal fun target(video: File, item: SubtitleDownloadQueue.Item, fileName: String? = null): File {
            val extension = fileName?.substringAfterLast('.', "")?.lowercase()?.takeIf { it in MediaExtensions.subtitle } ?: "srt"
            val flags = if (item.hearingImpaired) ".sdh" else ""
            return File(video.parentFile, "${video.nameWithoutExtension}.${item.language}$flags.$extension")
        }

        /** A subtitle file of the video in [language] which is there already ("Video.en.srt", "Video.en.sdh.srt"). */
        internal fun existing(video: File, language: String): File? {
            val stem = video.nameWithoutExtension
            return video.parentFile?.listFiles()?.firstOrNull { file ->
                val name = file.name
                file.isFile && name.startsWith("$stem.$language.", ignoreCase = true) &&
                        name.substringAfterLast('.').lowercase() in MediaExtensions.subtitle &&
                        !name.contains(".forced.", ignoreCase = true)
            }
        }

        /** Writes [bytes] as [target], next to it first. Null if it can't be written or a file of that name is there. */
        internal fun write(bytes: ByteArray, target: File): File? {
            if (target.exists()) return null
            return try {
                val part = File(target.parentFile, target.name + ".part")
                part.writeBytes(bytes)
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                target
            } catch (e: Exception) {
                logger.warn("the subtitle {} can't be written: {}", target, e.message)
                File(target.parentFile, target.name + ".part").delete()
                null
            }
        }
    }
}
