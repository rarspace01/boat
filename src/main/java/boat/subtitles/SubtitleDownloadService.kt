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
 * ([SubtitleSync]) first and only kept when it then lies on the speech of the video (`SUBTITLE_SYNC_MIN_FIT_PERCENT`).
 *
 * The account of OpenSubtitles may only download so many a day (VIP: 1000), so the [SubtitleDownloadQueue] is worked
 * through over days: when the downloads of today are used up it waits until OpenSubtitles renews them and then goes on
 * by itself ([resumeWhenDue]), also after a restart. Stopping it keeps the queue.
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
) {
    @Autowired
    constructor(openSubtitles: OpenSubtitles, lookups: SubtitleLookupService, settings: BoatSettings, sync: SubtitleSync) : this(
        openSubtitles,
        lookups,
        SubtitleDownloadQueue(SubtitleDownloadQueue.file(settings.cacheDir)),
        { settings.rcloneDir?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory } },
        Executor { Thread.ofVirtual().start(it) },
        Instant::now,
        sync,
        { settings.subtitleSyncMinFitPercent / 100.0 },
    )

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

    val canDownload: Boolean get() = openSubtitles.canDownload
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

    fun downloaded(relativePath: String): List<SubtitleDownloadQueue.Downloaded> = queue.downloaded(relativePath)

    fun isQueued(relativePath: String, language: String): Boolean = queue.isQueued(relativePath, language)

    /**
     * Queues the best hash match of each of the [videos] (paths below the library) in each of the [languages] and
     * starts. Only videos which were looked up have one. With [byId] (and ffsubsync installed) the best subtitle found by
     * id is queued for the languages without a hash match, to be synced. How many subtitles were added.
     */
    fun enqueue(videos: List<String>, languages: List<String>, byId: Boolean = false): Int {
        val root = library() ?: return 0
        val withSync = byId && canSync
        val items = videos.flatMap { relativePath ->
            val video = File(root, relativePath)
            val lookup = lookups.result(relativePath, video.length()) ?: return@flatMap emptyList()
            languages.mapNotNull { language ->
                best(lookup.matches, language)?.let { item(relativePath, language, it) }
                    ?: if (withSync) bestById(lookup.matches, language, video.name)?.let { item(relativePath, language, it).copy(sync = true) } else null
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
        SubtitleDownloadQueue.Item(relativePath, language, match.fileId!!, match.hearingImpaired)

    /** Goes on after a stop, at once unless it waits for the daily limit. */
    fun resume() {
        queue.paused = false
        lastProblem = null
        if (queue.resumeAt?.isAfter(clock()) != true) start()
    }

    /** Stops after the subtitle being downloaded, the queue is kept. */
    fun pause() {
        queue.paused = true
    }

    fun clear() = queue.clear()

    /** Goes on with the queue when it is due: after the daily limit renewed, a break after failures, a restart. */
    @Scheduled(fixedDelay = 10 * 60 * 1000, initialDelay = 2 * 60 * 1000)
    fun resumeWhenDue() {
        if (queue.paused || queue.size == 0 || queue.resumeAt?.isAfter(clock()) == true) return
        start()
    }

    @Synchronized
    private fun start(): Boolean {
        if (queue.paused || queue.size == 0 || !canDownload || queue.resumeAt?.isAfter(clock()) == true) return false
        if (!running.compareAndSet(false, true)) return false
        executor.execute {
            try {
                lastProblem = run()
            } catch (e: Exception) {
                logger.error("the subtitle download failed", e)
                lastProblem = "the subtitle download failed: ${e.message}"
                queue.resumeAt = clock().plus(BREAK_AFTER_FAILURES)
            } finally {
                running.set(false)
            }
        }
        return true
    }

    /** Works through the queue until it is empty, stopped, or the daily limit is reached. Why it ended early, if it did. */
    private fun run(): String? {
        val root = library() ?: return pauseWith("RCLONEDIR is not a local folder")
        queue.resumeAt = null
        var failedInARow = 0
        var loggedInAgain = false
        while (!queue.paused) {
            val item = queue.next() ?: break
            val video = File(root, item.relativePath)
            if (!video.isFile) { queue.drop(item); continue }
            existing(video, item.language)?.let { queue.done(item, it.name, clock()); continue }
            // checked before the download is asked for, which is counted
            if (item.sync && !sync.isAvailable) return pauseWith("ffsubsync is not installed, the subtitles found by id can't be synced")
            val session = login?.takeIf { Duration.between(it.loggedInAt, clock()) < SESSION_RENEWAL } ?: when (val result = logIn()) {
                is LoginResult.LoggedIn -> result.login
                is LoginResult.Refused -> return pauseWith(result.reason)
                is LoginResult.Failed -> return breakWith(result.reason)
            }
            when (val link = openSubtitles.downloadLink(item.fileId, session)) {
                is DownloadLink.Link -> {
                    link.resetAt?.let { queue.resetAt = it }
                    remaining = link.remaining
                    // the download is counted already, the file is fetched again rather than asking for it again
                    val bytes = (1..FETCH_ATTEMPTS).firstNotNullOfOrNull { openSubtitles.fetchFile(link) }
                    if (bytes == null) {
                        // each download asked for is counted, so it isn't asked for again and again while the files can't be fetched
                        queue.requeue(item)
                        return breakWith("the subtitle file of ${item.relativePath} couldn't be fetched")
                    } else if (item.sync) {
                        syncAndWrite(video, item, bytes, link.fileName)?.let { return pauseWith(it) }
                        failedInARow = 0
                    } else {
                        val written = write(bytes, target(video, item, link.fileName))
                            ?: return pauseWith("the subtitle couldn't be written next to ${item.relativePath}, is the library writable?")
                        queue.done(item, written.name, clock())
                        downloadedThisRun.incrementAndGet()
                        failedInARow = 0
                    }
                    if (link.remaining != null && link.remaining <= 0) return waitForTheNextDay()
                }
                DownloadLink.LimitReached -> return waitForTheNextDay()
                DownloadLink.LoggedOut -> {
                    login = null
                    if (loggedInAgain) return pauseWith("OpenSubtitles doesn't take the login, check OPENSUBTITLES_USER and OPENSUBTITLES_PASSWORD")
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
                    queue.rejected(item, result.reason, null, clock())
                }
                is SyncResult.Synced -> if (result.fit < minFit()) {
                    logger.info("the subtitle of {} fits only {} % after syncing, it isn't kept", item.relativePath, percent(result.fit))
                    queue.rejected(item, "fits only ${percent(result.fit)} % after syncing", result.fit, clock())
                } else {
                    val written = write(output.readBytes(), target(video, item, "synced.srt"))
                        ?: return "the subtitle couldn't be written next to ${item.relativePath}, is the library writable?"
                    logger.info("synced the subtitle of {} by {} s, it fits {} %", item.relativePath, result.offsetSeconds, percent(result.fit))
                    queue.done(item, written.name, clock(), result.fit)
                    downloadedThisRun.incrementAndGet()
                }
            }
            return null
        } finally {
            work.deleteRecursively()
        }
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
        queue.resumeAt = resumeAt
        remaining = 0
        logger.info("the subtitle downloads of today are used up, going on at {}", resumeAt)
        return null
    }

    /** Something which may pass by itself: on again in a while. */
    private fun breakWith(reason: String): String {
        queue.resumeAt = clock().plus(BREAK_AFTER_FAILURES)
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
            matches.filter { it.hashMatch && it.language == language && !it.foreignPartsOnly && it.fileId != null }
                .sortedWith(compareBy<SubtitleMatch> { it.hearingImpaired }.thenByDescending { it.downloadCount })
                .firstOrNull()

        fun percent(fit: Double): Int = Math.round(fit * 100).toInt()

        /**
         * The best of the subtitles found by id in [language] for syncing to the video [videoName]: no forced ones, the
         * release most like the video first ([SubtitleQueries.similarity]), then the ones without the sounds written
         * out, then the one downloaded most. Null if there is none.
         */
        internal fun bestById(matches: List<SubtitleMatch>, language: String, videoName: String): SubtitleMatch? =
            matches.filter { !it.hashMatch && it.language == language && !it.foreignPartsOnly && it.fileId != null }
                .sortedWith(
                    compareByDescending<SubtitleMatch> { SubtitleQueries.similarity(videoName, it.release) }
                        .thenBy { it.hearingImpaired }
                        .thenByDescending { it.downloadCount }
                )
                .firstOrNull()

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
