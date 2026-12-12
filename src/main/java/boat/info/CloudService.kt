package boat.info

import boat.config.BoatSettings
import boat.torrent.SeasonRelease
import boat.torrent.TorrentFile
import boat.torrent.TorrentHelper.determineTypeOfMedia
import boat.torrent.TorrentHelper.prepareTorrentName
import boat.torrent.TorrentType
import boat.utilities.LoggerDelegate
import boat.utilities.StringUtil
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.cache.Cache
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import org.springframework.util.StringUtils
import java.time.Duration
import java.time.Instant
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.stream.Collectors

@Service
class CloudService internal constructor(
    private val cloudFileService: CloudFileService,
    private val nanoTime: () -> Long,
    private val settings: BoatSettings = BoatSettings(),
) {
    @Autowired
    constructor(cloudFileService: CloudFileService, settings: BoatSettings) : this(cloudFileService, System::nanoTime, settings)

    /** For tests, with the settings of boat.cfg. */
    constructor(cloudFileService: CloudFileService) : this(cloudFileService, System::nanoTime)

    private class FolderCheck(val nanos: Long, val isReady: Boolean)

    @Volatile
    private var lastFolderCheck: FolderCheck? = null
    private val folderCheckLock = ReentrantLock()

    private class FreeSpaceCheck(val nanos: Long, val bytes: Long?)

    @Volatile
    private var lastFreeSpaceCheck: FreeSpaceCheck? = null
    private val freeSpaceCheckLock = ReentrantLock()

    companion object {
        private val logger by LoggerDelegate()
        private val FOLDER_READY_NANOS = TimeUnit.DAYS.toNanos(1)
        private val FOLDER_RETRY_NANOS = TimeUnit.MINUTES.toNanos(1)
        private val FREE_SPACE_NANOS = TimeUnit.MINUTES.toNanos(10)

        /**
         * A letter folder of the library ([basePath] is `RCLONEDIR`), e.g. "remote:Library/Movies/A/": also the key of its
         * listing in the `filesCache`, whoever forgets a listing builds the key with this.
         */
        fun letterFolder(basePath: String?, typeFolder: String, letter: String): String = "$basePath/$typeFolder/$letter/"

        /** How many folders [refreshListings] lists at a time, more mostly wait for the remote. */
        const val LISTING_PARALLELISM = 4
    }

    /**
     * Whether the target folder (`RCLONEDIR`) can be listed. Checked on the start, a success is kept for a day (so an
     * expired token is noticed). A failure is checked again after a minute, so a remote which is late or was fixed
     * doesn't need a restart. Only one check runs at a time, while it waits for a hanging remote the others get the last answer.
     */
    val isTargetFolderReady: Boolean
        get() {
            val last = lastFolderCheck
            val now = nanoTime()
            if (last != null && now - last.nanos < (if (last.isReady) FOLDER_READY_NANOS else FOLDER_RETRY_NANOS)) return last.isReady
            if (!folderCheckLock.tryLock()) return last?.isReady ?: false
            try {
                val path = settings.rcloneDir
                val isReady = path != null && cloudFileService.isDirectoryReachable(path)
                if (isReady) logger.info("target folder [{}] is ready", path) else logger.error("target folder [{}] can't be listed, nothing is downloaded until it can", path)
                lastFolderCheck = FolderCheck(nanoTime(), isReady)
                return isReady
            } finally {
                folderCheckLock.unlock()
            }
        }

    @EventListener(ApplicationReadyEvent::class)
    fun verifyTargetFolderOnStart() {
        isTargetFolderReady
    }

    /**
     * The free space on the remote of the target folder in bytes, null if unknown. Kept for ten minutes; while a check
     * runs, the others get the last answer instead of waiting for rclone.
     */
    val freeSpaceInBytes: Long?
        get() {
            val last = lastFreeSpaceCheck
            val now = nanoTime()
            if (last != null && now - last.nanos < FREE_SPACE_NANOS) return last.bytes
            if (!freeSpaceCheckLock.tryLock()) return last?.bytes
            try {
                val path = settings.rcloneDir
                val bytes = if (path == null) null else cloudFileService.getFreeSpaceInBytes(path)
                lastFreeSpaceCheck = FreeSpaceCheck(nanoTime(), bytes)
                return bytes
            } finally {
                freeSpaceCheckLock.unlock()
            }
        }

    /** The next [freeSpaceInBytes] asks rclone again, e.g. after a download filled some of the space. */
    fun forgetFreeSpace() {
        lastFreeSpaceCheck = null
    }

    private fun deductSeriesNameFrom(preparedTorrentName: String): String {
        return Arrays.stream(
            preparedTorrentName
                .lowercase(Locale.getDefault())
                .trim { it <= ' ' }
                .replace("s[0-9]+e[0-9]+.*".toRegex(), "")
                .replace("season[.\\s]?[0-9-]+.*".toRegex(), "")
                .trim { it <= ' ' }
                .replace("\\s+".toRegex(), ".")
                .split("\\.".toRegex())
                .dropLastWhile { it.isEmpty() }
                .toTypedArray()
        )
            .map { str: String -> StringUtils.capitalize(str) }
            .collect(Collectors.joining("."))
    }

    fun buildDestinationPathWithTypeOfMediaWithoutSubFolders(
        torrentName: String?,
        typeOfMedia: TorrentType
    ): String {
        val basePath = settings.rcloneDir
        val preparedTorrentName = prepareTorrentName(torrentName)
        val firstTorrentLetter = StringUtil.deductFirstTorrentLetter(preparedTorrentName)
        return letterFolder(basePath, typeOfMedia.type, firstTorrentLetter)
    }

    /**
     * The files of the library for any of the names (e.g. a title and its id), whole words only, otherwise short titles
     * like "It" or "Up" match nearly every file. The library has no apostrophes in its names, so "Opave's Etifan" finds
     * "Opaves Etifan" (and the other way round). The names are looked for in one pass over the files.
     */
    fun findExistingFiles(searchNames: List<String>): List<String> {
        val start = Instant.now()
        val names = searchNames.map { name -> withoutApostrophes(name).split(Regex("\\s")).filter { it.isNotEmpty() } }
            .filter { it.isNotEmpty() }
            .map { words -> words to words.map { Regex("(?iu)(?<![\\p{L}\\p{N}])" + Regex.escape(it) + "(?![\\p{L}\\p{N}])") } }
        if (names.isEmpty()) return emptyList()
        val basePath = settings.rcloneDir ?: ""
        return foldedListings().flatMap { listing ->
            listing.files.filterIndexed { index, _ ->
                val fileName = listing.folded[index]
                // the plain contains rules out nearly all files before the slower whole word patterns
                names.any { (words, patterns) ->
                    words.all { fileName.contains(it, ignoreCase = true) } && patterns.all { it.containsMatchIn(fileName) }
                }
            }
        }.map { it.removePrefix(basePath) }
            .also { logger.info("Find files took: {}", Duration.between(start, Instant.now())) }
    }

    private fun withoutApostrophes(value: String) = StringUtil.foldAccents(value.replace("'", ""))

    /** A listing of a letter folder and its names as [findExistingFiles] compares them, in the same order. */
    private class FoldedListing(val files: List<String>, val folded: List<String>)

    private val foldedListingsByFolder = java.util.concurrent.ConcurrentHashMap<String, FoldedListing>()

    /**
     * The listings of the letter folders with their names folded ([withoutApostrophes]) once per listing: the cache hands
     * out the same listing until it is listed again, the next search of the files reuses the folded names.
     */
    private fun foldedListings(): List<FoldedListing> =
        letterFolders(TorrentType.entries).map { folder ->
            val files = cloudFileService.getFilesInPath(folder).orEmpty()
            foldedListingsByFolder[folder]?.takeIf { it.files === files }
                ?: FoldedListing(files, files.map(::withoutApostrophes)).also { foldedListingsByFolder[folder] = it }
        }

    fun getAllFiles(): List<String> =
        letterFolders(TorrentType.entries).flatMap { destinationPath ->
            logger.debug("Searching in {}", destinationPath)
            cloudFileService.getFilesInPath(destinationPath).orEmpty()
        }

    /** The letter folders of the [types], their listings are cached (see [CloudFileService.getFilesInPath]). */
    fun letterFolders(types: List<TorrentType>): List<String> =
        // the same for the same library, only built again if RCLONEDIR changes
        letterFoldersByLibrary.computeIfAbsent(settings.rcloneDir to types.toList()) {
            "abcdefghijklmnopqrstuvwxyz+0".map { it.toString() }.flatMap { letter ->
                types.map { buildDestinationPathWithTypeOfMediaWithoutSubFolders(letter, it) }
            }
        }

    private val letterFoldersByLibrary = java.util.concurrent.ConcurrentHashMap<Pair<String?, List<TorrentType>>, List<String>>()

    /**
     * Lists the [folders] again and replaces their listings in [filesCache], the cache of
     * [CloudFileService.getFilesInPath]. The old listing is only replaced once the new one is there, and stays if rclone
     * can't list the folder: the search and the queue keep seeing the library meanwhile and don't start listings of their
     * own. [LISTING_PARALLELISM] folders are listed at a time. Returns how many folders were listed.
     */
    fun refreshListings(folders: Collection<String>, filesCache: Cache?): Int {
        val distinctFolders = folders.filter { it.isNotBlank() }.distinct()
        if (distinctFolders.isEmpty()) return 0
        val listed = AtomicInteger()
        val executor = Executors.newFixedThreadPool(minOf(LISTING_PARALLELISM, distinctFolders.size))
        try {
            distinctFolders.map { folder ->
                executor.submit {
                    val files = cloudFileService.getFilesInPathUncached(folder)
                    if (files != null) {
                        filesCache?.put(folder, files)
                        listed.incrementAndGet()
                    } else {
                        logger.warn("couldn't list [{}], its last listing stays", folder)
                    }
                }
            }.forEach { it.get() }
        } finally {
            executor.shutdownNow()
        }
        return listed.get()
    }

    /** The folder of a download without a matched title, by the kind of files in it. */
    fun buildDestinationPath(name: String?, filesFromTorrent: List<TorrentFile>): Pair<String, String> =
        buildDestinationPathWithTypeOfMedia(name, determineTypeOfMedia(filesFromTorrent))

    private fun buildDestinationPathWithTypeOfMedia(name: String?, torrentType: TorrentType): Pair<String, String> {
        val basePath = settings.rcloneDir
        val preparedTorrentName = prepareTorrentName(name)
        val torrentNameFirstLetterDeducted = StringUtil.deductFirstTorrentLetter(preparedTorrentName)
        var optionalSeriesString = ""
        if (TorrentType.SERIES_SHOWS == torrentType) {
            optionalSeriesString = deductSeriesNameFrom(preparedTorrentName) + "/"
        }
        return Pair(
            torrentNameFirstLetterDeducted,
            (basePath + "/" + torrentType.type + "/" + torrentNameFirstLetterDeducted + "/"
                    + optionalSeriesString)
        )
    }

}

/**
 * The files of the library of a title, [findExistingFiles] by its [title] and [remoteMediaId]. With a [season] only the
 * files in the folder of that season count (other seasons of the show don't), with an [episode] as well only that
 * episode. Then only the id is looked for if there is one, the title of a series is often part of others.
 */
fun CloudService.findExistingFilesOf(title: String, remoteMediaId: String?, season: Int? = null, episode: Int? = null): List<String> =
    if (season == null) {
        findExistingFiles(listOfNotNull(title, remoteMediaId))
    } else {
        findExistingFiles(listOf(remoteMediaId ?: title))
            .filter { it.contains("/Season $season/") }
            .filter { episode == null || SeasonRelease.isEpisode(it.substringAfterLast('/'), season, episode) }
    }
