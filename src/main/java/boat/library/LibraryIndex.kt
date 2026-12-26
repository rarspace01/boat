package boat.library

import boat.core.Workers
import boat.core.Caches
import boat.core.BoatSettings
import boat.releases.DubbedVersion
import boat.releases.SeasonRelease
import boat.releases.TorrentType
import boat.core.LoggerDelegate
import boat.core.StringUtil
import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The listings of the letter folders of the library ("remote:Library/Movies/A/"), which the search and the queue look
 * up the existing files in. It owns them: their keys, when they are listed again and the status of the last refresh.
 * Nothing else keeps listings of the library.
 */
@Service
class LibraryIndex internal constructor(
    private val cloudFileService: CloudFileService,
    private val settings: BoatSettings,
    private val listings: Cache<String, List<String>>,
    private val workers: Workers = Workers.SHARED,
) {
    @Autowired
    constructor(cloudFileService: CloudFileService, settings: BoatSettings, workers: Workers) : this(cloudFileService, settings, newListingCache(), workers)

    /** For tests. */
    constructor(cloudFileService: CloudFileService, settings: BoatSettings) : this(cloudFileService, settings, newListingCache())

    /** For tests, with the settings of boat.cfg. */
    constructor(cloudFileService: CloudFileService) : this(cloudFileService, BoatSettings())

    /** A refresh of all letter folders: when it ended, how long it took and how many folders it listed. */
    data class Refresh(val finishedAt: Instant, val duration: Duration, val folders: Int)

    /** Whether all letter folders were listed once, before that the search doesn't see the whole library. */
    val isFilled: Boolean get() = isFilledValue

    /** The last refresh of all letter folders which finished, null before the first one. */
    val lastRefresh: Refresh? get() = lastRefreshValue

    /** When the refresh of all letter folders which is running started, null if none is running. */
    val refreshStartedAt: Instant? get() = refreshStartedAtValue

    @Volatile
    private var isFilledValue = false

    @Volatile
    private var lastRefreshValue: Refresh? = null

    @Volatile
    private var refreshStartedAtValue: Instant? = null

    companion object {
        private val logger by LoggerDelegate()


        private const val LETTERS = "abcdefghijklmnopqrstuvwxyz+0"

        private val remoteMediaIdPattern = "\\{?(tmdb|tvdb)-(\\d+)}?".toRegex(RegexOption.IGNORE_CASE)
        private val remoteMediaIdInPathPattern = "\\{(tmdb|tvdb)-(\\d+)}".toRegex(RegexOption.IGNORE_CASE)

        /**
         * True if the [path] of a file found by its title is of another title than [remoteMediaId] (`{tmdb-123}`,
         * `{tvdb-456}`) of the [type]: it names another id of the same database, or is in the folder of the other type
         * (a show for a movie). Only a series counts a file with an id of the other database, it moves from its TMDB id
         * to its TVDB id; a TVDB id is always a series. False without [remoteMediaId] or if it can't be told.
         */
        internal fun isOfAnotherTitle(path: String, remoteMediaId: String?, type: TorrentType? = null): Boolean {
            val (provider, id) = remoteMediaId?.let { remoteMediaIdPattern.matchEntire(it.trim()) }?.destructured ?: return false
            // a TVDB id is always a series
            val knownType = type ?: TorrentType.SERIES_SHOWS.takeIf { provider.equals("tvdb", ignoreCase = true) }
            val otherType = when (knownType) {
                TorrentType.MOVIES -> TorrentType.SERIES_SHOWS
                TorrentType.SERIES_SHOWS -> TorrentType.MOVIES
                else -> null
            }
            if (otherType != null && "/${otherType.type}/" in "/$path") return true
            val ids = remoteMediaIdInPathPattern.findAll(path).map { it.groupValues[1].lowercase() to it.groupValues[2] }.toSet()
            if (provider.lowercase() to id in ids) return false
            // the id of the other database may be the same series, before or after it moved to its TVDB id
            val maybeTheSameSeries = knownType != TorrentType.MOVIES && (knownType == TorrentType.SERIES_SHOWS || ids.any { it.first == "tvdb" })
            return ids.any { (otherProvider, _) -> otherProvider == provider.lowercase() || !maybeTheSameSeries }
        }

        private fun newListingCache(): Cache<String, List<String>> =
            Caffeine.newBuilder().expireAfterWrite(Caches.LIBRARY_LISTINGS).build()

        /** See [LibraryLayout.letterFolder]. */
        fun letterFolder(basePath: String?, typeFolder: String, letter: String): String = LibraryLayout.letterFolder(basePath, typeFolder, letter)
    }

    /**
     * The files of the letter folder, listed if it isn't known yet, null if it can't be listed. An empty or missing
     * folder is kept like any other, only a failed listing is tried again the next time.
     */
    fun listing(folder: String): List<String>? =
        listings.getIfPresent(folder) ?: cloudFileService.getFilesInPath(folder)?.also { listings.put(folder, it) }

    /** The letter folder of a [name] (its first letter, see [LibraryLayout.letterOf]) for the [type]. */
    fun letterFolderOf(name: String?, type: TorrentType): String = LibraryLayout.letterFolderOf(settings.rcloneDir, name, type)

    /** The letter folders of the [types]. */
    fun letterFolders(types: List<TorrentType>): List<String> =
        // the same for the same library, only built again if RCLONEDIR changes
        letterFoldersByLibrary.computeIfAbsent(settings.rcloneDir to types.toList()) {
            LETTERS.map { it.toString() }.flatMap { letter -> types.map { letterFolderOf(letter, it) } }
        }

    private val letterFoldersByLibrary = ConcurrentHashMap<Pair<String?, List<TorrentType>>, List<String>>()

    /** The letter folder of a file or folder of the library, given relative to the [root], like "Movies/A/A Movie (2020)". */
    fun letterFolderOfPath(root: String, relativePath: String): String? =
        relativePath.split('/').takeIf { it.size > 2 }?.let { segments -> letterFolder(root, segments[0], segments[1]) }

    /** Forgets the listing of the letter folder, it is listed again when it is asked for (after a change in the library). */
    fun forget(folder: String) {
        listings.invalidate(folder)
    }

    /** Lists all letter folders again, the search sees the whole library afterwards ([isFilled]). Returns how many were listed. */
    fun refreshAll(): Int {
        val started = Instant.now()
        refreshStartedAtValue = started
        try {
            val folders = letterFolders(TorrentType.entries)
            val listed = refresh(folders)
            val finished = Instant.now()
            logger.info("refreshed the library index in {}, {} of {} folders listed", Duration.between(started, finished), listed, folders.size)
            lastRefreshValue = Refresh(finished, Duration.between(started, finished), listed)
            isFilledValue = true
            return listed
        } finally {
            refreshStartedAtValue = null
        }
    }

    /** Lists the letter folders of the index letters again, e.g. "A" or "0" as [LibraryLayout.letterOf] gives them. */
    fun refreshLetters(letters: Collection<String>): Int {
        logger.info("refreshing the library index for the letters {}", letters)
        val folders = letters.filter { it.isNotBlank() }.distinct().flatMap { letter -> TorrentType.entries.map { letterFolderOf(letter, it) } }
        return refresh(folders)
    }

    /**
     * Lists the [folders] again and replaces their listings. The old listing is only replaced once the new one is there,
     * and stays if rclone can't list the folder: the search and the queue keep seeing the library meanwhile and don't
     * start listings of their own. [Workers.libraryListings] tells how many folders are listed at a time. Returns how many
     * folders were listed.
     */
    fun refresh(folders: Collection<String>): Int {
        val distinctFolders = folders.filter { it.isNotBlank() }.distinct()
        if (distinctFolders.isEmpty()) return 0
        val listed = AtomicInteger()
        distinctFolders.map { folder ->
            workers.libraryListings.submit {
                val files = cloudFileService.getFilesInPath(folder)
                if (files != null) {
                    listings.put(folder, files)
                    listed.incrementAndGet()
                } else {
                    logger.warn("couldn't list [{}], its last listing stays", folder)
                }
            }
        }.forEach { it.get() }
        return listed.get()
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

    /**
     * The files of the library of a title, [findExistingFiles] by its [title] and [remoteMediaId]. With a [season] only
     * the files in the folder of that season count (other seasons of the show don't), with an [episode] only the files
     * which hold that episode (the series or other episodes of it existing doesn't count), in any folder of the show and
     * also in a double episode ("S01E02-E03"). Then only the id is looked for if there is one, the title of a series is
     * often part of others.
     *
     * A file found by the title which is of another title ([isOfAnotherTitle]) doesn't count: one with another id,
     * like the remake of another year, or of the other [type], a show of the same name for a movie. One without an id
     * can't be told apart and counts. A dubbed version ([DubbedVersion]) only counts [withDubbed]: the original is still wanted.
     */
    fun findExistingFilesOf(
        title: String, remoteMediaId: String?, season: Int? = null, episode: Int? = null, type: TorrentType? = null, withDubbed: Boolean = false,
    ): List<String> =
        when {
            season == null -> findExistingFiles(listOfNotNull(title, remoteMediaId)).filterNot { isOfAnotherTitle(it, remoteMediaId, type) }
            // the name of the file tells the episode, wherever it is in the show, also as part of a double episode
            episode != null -> findExistingFiles(listOf(remoteMediaId ?: title))
                .filter { SeasonRelease.holdsEpisode(it.substringAfterLast('/'), season, episode) }
            else -> findExistingFiles(listOf(remoteMediaId ?: title)).filter { it.contains("/Season $season/") }
        }.filter { withDubbed || !DubbedVersion.isDubbed(it) }

    /** All files of the library. */
    fun getAllFiles(): List<String> = letterFolders(TorrentType.entries).flatMap { listing(it).orEmpty() }

    private fun withoutApostrophes(value: String) = StringUtil.foldAccents(value.replace("'", ""))

    /** A listing of a letter folder and its names as [findExistingFiles] compares them, in the same order. */
    private class FoldedListing(val files: List<String>, val folded: List<String>)

    private val foldedListingsByFolder = ConcurrentHashMap<String, FoldedListing>()

    /**
     * The listings of the letter folders with their names folded ([withoutApostrophes]) once per listing: the same
     * listing is handed out until it is listed again, the next search of the files reuses the folded names.
     */
    private fun foldedListings(): List<FoldedListing> =
        letterFolders(TorrentType.entries).map { folder ->
            val files = listing(folder).orEmpty()
            foldedListingsByFolder[folder]?.takeIf { it.files === files }
                ?: FoldedListing(files, files.map(::withoutApostrophes)).also { foldedListingsByFolder[folder] = it }
        }
}
