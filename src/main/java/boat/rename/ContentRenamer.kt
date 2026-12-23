package boat.rename

import boat.core.BoatSettings
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.rename.FileAttributes.isMovieFile
import boat.rename.FileAttributes.subtitleExtensions
import boat.rename.FileAttributes.videoExtensions
import boat.rename.JunkDetector.getSkipReason
import boat.rename.LibraryFolders.isInExtrasFolder
import boat.rename.MovieNameParser.normalizeMovieTitle
import boat.rename.SubtitlePlacement.RunVideos
import boat.core.LoggerDelegate
import boat.core.Workers
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import kotlin.io.path.createTempDirectory
import kotlin.io.path.moveTo
import org.springframework.stereotype.Service

/**
 * Renames and moves the media files of a directory into the library. The work is done by the classes in
 * `boat.rename`, from the file name to the new path:
 * [JunkDetector] (names and files that are no title), [NameCleaner] (title of a name), [EpisodeParser] (seasons and
 * episodes), [FileAttributes] (resolution, codec, subtitle language), [LibraryFolders] (what the folders say),
 * [MediaNameParser] (the show of a series file), [MovieNameParser] (title and year of a movie), [MovieMatcher]
 * (finding the movie in the media proxy) and [LibraryPaths] (the new path).
 */
@Service
class ContentRenamer(
    val mediaProxyService: MediaProxyService,
    private val settings: BoatSettings = BoatSettings(),
    /** [Workers.renameFiles] identifies the files of a test run at the same time. */
    workers: Workers = Workers.SHARED,
) {

    private val logger by LoggerDelegate()

    private val movieMatcher = MovieMatcher(mediaProxyService)

    private val identifyExecutor = workers.renameFiles

    companion object {
        /** How many files of a test run are identified in front of the one which is worked on. */
        private const val AHEAD = 64

        // extras released on their own, e.g. "Some.Movie.Extras-Grym"
        private val extrasReleaseFolderPattern = "(?i)[\\s._-]extras(?:-[a-z0-9]+)?$".toRegex()

        // Plex names extras behind a dash, "Uveki.Goba/Abaconep Tico-other.mkv"
        val plexExtraSuffixPattern = "(?i)-(?:behindthescenes|deleted|featurette|interview|scene|short|trailer|other)$".toRegex()
    }

    /**
     * Renames and moves the media files below [path] into the library at [basePath] (default `RCLONEDIR` of boat.cfg).
     * With [skipFilesWithRemoteId] (the default) files that already carry a remote media id like `{tmdb-123}` are left
     * alone, so no lookups are made for the files that were renamed before; only a srt file without a language in its name
     * gets the one of its text. Turn it off to check them again.
     * Returns what was moved, or what would be moved in a test run.
     */
    fun processFilesFromDirectory(
        path: String, logFile: File? = null, isTestRun: Boolean = true, basePath: String? = null, skipFilesWithRemoteId: Boolean = true,
        /** Filled while the run goes on, so its progress can be shown; another run may have filled it before. */
        result: RunResult = RunResult(),
    ): RunResult {
        val writer = logFile?.let { BufferedWriter(FileWriter(it, true)) }
        val searchesBefore = mediaProxyService.onlineSearches
        try {
            if (isTestRun) {
                // nothing moves, so the files can be identified at the same time, in front of the one which is worked on;
                // what is done with them (targets, marks of duplicates, subtitles) still goes in their order
                val files = mutableListOf<File>()
                val listed = listFolder(File(path), files, result)
                Lookahead(files, skipFilesWithRemoteId).use { lookahead ->
                    processFilesFromDirectoryInternal(path, writer, isTestRun, basePath, HashSet(), HashMap(), RunVideos(), skipFilesWithRemoteId, result, listed, lookahead)
                }
            } else {
                // a moved file changes the folders the files after it are identified by, one after the other as they are worked on
                processFilesFromDirectoryInternal(path, writer, isTestRun, basePath, HashSet(), HashMap(), RunVideos(), skipFilesWithRemoteId, result)
            }
            return result
        } finally {
            result.timings.onlineSearches.addAndGet(mediaProxyService.onlineSearches - searchesBefore)
            writer?.flush()
            writer?.close()
            mediaProxyService.saveCache()
        }
    }

    /** A file and where the renaming puts it. */
    data class Move(val source: File, val target: File)

    /**
     * What a run of [processFilesFromDirectory] did: the [moves] (in a test run the ones it would do), the [collisions]
     * which weren't moved because the target is taken, the [failed] moves and the files nothing was found for. It can be
     * read while the run fills it: the lists only grow, [filesChecked] and [currentFolder] tell how far it is.
     */
    class RunResult {
        val moves: MutableList<Move> = java.util.concurrent.CopyOnWriteArrayList()
        val collisions: MutableList<Move> = java.util.concurrent.CopyOnWriteArrayList()
        val failed: MutableList<Move> = java.util.concurrent.CopyOnWriteArrayList()
        val unidentified: MutableList<File> = java.util.concurrent.CopyOnWriteArrayList()

        @Volatile
        var filesChecked: Int = 0

        @Volatile
        var currentFolder: File? = null

        /** Where the time of the run goes. */
        val timings = RenameTimings()
    }

    /** [seasonAndEpisode] is only read when it is asked for, see [identify]. */
    private class Identification(
        val extractedName: String, val year: Int?, private val seasonAndEpisode: Lazy<Pair<Int?, Int?>>, val mediaResult: MediaItem?,
        /** Why the file is left alone without a lookup. */
        val skipReason: String? = null,
        /** A srt file which is left alone but lacks the language in its name: its name with the one of its text. */
        val nameWithLanguage: File? = null,
    ) {
        val season: Int? get() = seasonAndEpisode.value.first
        val episode: Int? get() = seasonAndEpisode.value.second
    }

    /**
     * What [file] is, from its path and the files next to it. Without [trustRemoteMediaId] an id like `{tmdb-123}` in
     * the path is ignored and the title is searched again.
     */
    private fun identify(file: File, skipFilesWithRemoteId: Boolean, trustRemoteMediaId: Boolean, lookups: LookupTimer? = null): Identification {
        val fullName = file.absolutePath
        // only read when it is needed: a number of the name like the year of "Kapodo (1999)" could be S19E99, which is
        // decided by the names of all files of the folder, read anew for each file; for every movie of a letter folder
        // and for the files which are skipped for their id that took most of a rename run on a mount
        val parsedSeasonAndEpisode = lazy { EpisodeParser.extractSeason(file) to EpisodeParser.extractEpisode(file) }

        val isSeriesPath = file.absolutePath.contains("/Series-Shows/", ignoreCase = true) ||
                file.absolutePath.contains("\\Series-Shows\\", ignoreCase = true) ||
                file.absolutePath.contains("/Series/", ignoreCase = true) ||
                file.absolutePath.contains("/TV/", ignoreCase = true) ||
                file.absolutePath.contains("/Shows/", ignoreCase = true) ||
                file.absolutePath.contains("/Anime/", ignoreCase = true) ||
                file.absolutePath.contains("/Cartoons/", ignoreCase = true)

        // the former "Documentaries" folder is drained into the movies and series: documentaries without episodes are movies
        val isMoviePath = file.absolutePath.contains("/Movies/", ignoreCase = true) ||
                file.absolutePath.contains("\\Movies\\", ignoreCase = true) ||
                file.absolutePath.contains("/Films/", ignoreCase = true) ||
                file.absolutePath.contains("/Documentaries/", ignoreCase = true)

        // the folder wins over season/episode detection, titles like "Apitig 13" would be detected as episode,
        // only explicit series markers move a file from the movies folder to the series
        val isSeriesInMoviePath = isMoviePath && !isSeriesPath && LibraryFolders.hasSeriesMarkers(file)
        val isMovieInSeriesPath = isSeriesPath && !isMoviePath && LibraryFolders.isMovieInSeriesFolder(file)
        val mediaIndicator = when {
            isMovieInSeriesPath -> MediaType.Movie
            isSeriesPath || isSeriesInMoviePath -> MediaType.Series
            isMoviePath -> MediaType.Movie
            parsedSeasonAndEpisode.value.let { (season, episode) -> episode != null || season != null } -> MediaType.Series
            else -> null
        }

        // extract Movie or TV show name from full path
        val nameAndYear = if (isMovieInSeriesPath) {
            MovieNameParser.extractMovieInSeriesNameAndYear(file)
        } else if (mediaIndicator == MediaType.Movie) {
            // a year from the future is part of a hash like [6D2027D6]
            val currentYear = java.time.Year.now().value
            MovieNameParser.extractMovieNameAndYear(file).let { (name, movieYear) -> Pair(name, movieYear ?: MediaNameParser.extractYear(fullName)?.takeIf { it <= currentYear }) }
        } else {
            val seriesName = if (isSeriesInMoviePath) LibraryFolders.removeEpisodeNumber(MediaNameParser.extractName(file), file) else MediaNameParser.extractName(file)
            // a year from the future is part of a hash like [6D2027D6]
            val currentYear = java.time.Year.now().value
            Pair(seriesName, MediaNameParser.extractYear(fullName)?.takeIf { it <= currentYear })
        }
        var extractedName = nameAndYear.first
        var year = nameAndYear.second

        val skipReason = getSkipReason(file)
            ?: if (isMoviePath && (isInExtrasFolder(file) || isInExtrasReleaseFolder(file) || plexExtraSuffixPattern.containsMatchIn(file.nameWithoutExtension))) "extras" else if (mediaIndicator == MediaType.Movie && !isMovieFile(file)) "no movie file" else null
        if (skipReason != null) return Identification(extractedName, year, parsedSeasonAndEpisode, null, skipReason)

        // already renamed files carry their remote media id, the one closest to the file wins
        val remoteMediaId = if (trustRemoteMediaId) remoteMediaIdPattern.findAll(fullName).lastOrNull()?.value else null
        if (skipFilesWithRemoteId && remoteMediaId != null) {
            return Identification(extractedName, year, parsedSeasonAndEpisode, null, "already has $remoteMediaId", FileAttributes.withLanguageOfText(file))
        }
        var mediaResult = lookups.lookup {
            remoteMediaId?.let { mediaProxyService.findByRemoteMediaId(it, extractedName, mediaIndicator) }
                ?: if (isMovieInSeriesPath && year == null) movieMatcher.searchMovieByTitle(extractedName)
                else movieMatcher.searchMediaForFile(extractedName, year, mediaIndicator, (isSeriesPath && !isMovieInSeriesPath) || isSeriesInMoviePath)
        }
        // a movie put into a series folder by mistake, named like a movie release ("Kapodo 2 1990 BluRay 720p.mkv"): no
        // show is called like it, so it is looked for as movie
        if (mediaResult == null && remoteMediaId == null && mediaIndicator == MediaType.Series && isSeriesPath && !isMoviePath &&
            LibraryFolders.mayBeMovieInSeriesFolder(file)
        ) {
            val (movieName, movieYear) = MovieNameParser.extractMovieInSeriesNameAndYear(file)
            if (movieYear != null) {
                lookups.lookup { movieMatcher.searchMediaForFile(movieName, movieYear, MediaType.Movie, isSeriesPath = false) }?.takeIf { it.type == MediaType.Movie }?.let { movie ->
                    mediaResult = movie
                    extractedName = movieName
                    year = movieYear
                }
            }
        }

        var seasonAndEpisode = parsedSeasonAndEpisode
        if (mediaResult != null) {
            // a movie has neither
            val (parsedSeason, episode) = EpisodeParser.extractSeasonAndEpisode(file, mediaResult)
            var season = parsedSeason
            // a part of the show numbered from season 1 on ("Bogabo Part II.S01E15" is S02E15 if season 2 is "Part 2")
            if (season != null && mediaResult.type == MediaType.Series) lookups.lookup { namedSeason(file, mediaResult) }?.let { season = it }
            seasonAndEpisode = lazyOf(season to episode)
            // the path has no year, so take the year of the looked up show (but not a future one from a hash)
            if (year == null) {
                year = mediaResult.year?.takeIf { it <= java.time.Year.now().value }
            }
            // movies are named by the year of their premiere like IMDb and the release groups do, TMDB dates a movie
            // by its first theatrical release, which can be later (Casablanca 1942 / 1943, The Evil Dead 1981 / 1983)
            if (mediaResult.type == MediaType.Movie) {
                val releaseYears = lookups.lookup { mediaProxyService.theatricalYearsOf(mediaResult) }
                val premiereYear = releaseYears.minOrNull()
                if (premiereYear != null && (year == null || year in releaseYears)) {
                    year = premiereYear
                    // the name of the movie is built from the year of the item
                    mediaResult = mediaResult.copy(year = premiereYear).also {
                        it.aliases = mediaResult.aliases
                        it.seasonCount = mediaResult.seasonCount
                        it.imdbId = mediaResult.imdbId
                    }
                }
            }
        }
        return Identification(extractedName, year, seasonAndEpisode, mediaResult)
    }

    /** The time one [identify] spent on lookups, for [RenameTimings.Phase.LOOKUPS]. */
    private class LookupTimer {
        var nanos = 0L
    }

    private inline fun <T> LookupTimer?.lookup(block: () -> T): T {
        if (this == null) return block()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            nanos += System.nanoTime() - start
        }
    }

    /** What [identify] found for a file, how long it took and how much of it were lookups. */
    private class Identified(val identification: Identification, val nanos: Long, val lookupNanos: Long)

    private fun identifyTimed(file: File, skipFilesWithRemoteId: Boolean): Identified {
        val lookups = LookupTimer()
        val start = System.nanoTime()
        val identification = identify(file, skipFilesWithRemoteId, trustRemoteMediaId = true, lookups)
        return Identified(identification, System.nanoTime() - start, lookups.nanos)
    }

    /**
     * A folder of a test run, listed before the run: its entries in the order they are worked on, a file with its index
     * among all files of the run ([Lookahead]), a folder with what is listed of it.
     */
    private class ListedFolder(val entries: List<ListedEntry>, val listingNanos: Long)

    private class ListedEntry(val file: File, val fileIndex: Int, val folder: ListedFolder?)

    /** Lists [folder] and its folders, its files are added to [files] in the order the run works on them. */
    private fun listFolder(folder: File, files: MutableList<File>, result: RunResult): ListedFolder {
        result.currentFolder = folder
        val start = System.nanoTime()
        val listing = orderedListing(folder)
        val listingNanos = System.nanoTime() - start
        result.timings.add(RenameTimings.Phase.LISTING, listingNanos)
        val entries = listing.orEmpty().map { (file, isFile) ->
            if (isFile) ListedEntry(file, files.size, null).also { files += file }
            else ListedEntry(file, -1, listFolder(file, files, result))
        }
        return ListedFolder(entries, listingNanos)
    }

    // the videos first and the folders of subtitles last, a subtitle follows the name and the mark its video got
    private fun orderedListing(folder: File): List<Pair<File, Boolean>>? =
        folder.listFiles()?.sortedBy {
            when {
                it.extension.lowercase() in videoExtensions -> 0
                it.name.lowercase() in OrphanSubtitles.subtitleFolderNames -> 2
                else -> 1
            }
        }?.map { it to it.isFile }

    /**
     * Identifies the [files] of a test run on [identifyExecutor], up to [AHEAD] files in front of the one asked for, so
     * the files which are worked on next are there first.
     */
    private inner class Lookahead(private val files: List<File>, private val skipFilesWithRemoteId: Boolean) : AutoCloseable {
        private val futures = arrayOfNulls<Future<Identified>>(files.size)
        private var submitted = 0

        fun get(index: Int): Identified {
            while (submitted < files.size && submitted <= index + AHEAD) {
                val file = files[submitted]
                futures[submitted] = identifyExecutor.submit(Callable { identifyTimed(file, skipFilesWithRemoteId) })
                submitted++
            }
            val future = futures[index] ?: error("${files[index]} was taken already")
            futures[index] = null
            return try {
                future.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }

        /** The files which are not needed any more, the run failed. */
        override fun close() {
            futures.forEach { it?.cancel(true) }
        }
    }

    /**
     * The season named by the title in front of `SxxEyy` of [file] ([NamedSeasons]), null if it names none. The names of
     * the seasons are only looked up if the title has words which are not in the name of the show.
     */
    private fun namedSeason(file: File, mediaResult: MediaItem): Int? {
        val id = mediaResult.id ?: return null
        val name = FileAttributes.decodeIfEncoded(file.nameWithoutExtension)
        val match = EpisodeParser.explicitSeasonEpisodePattern.find(name) ?: return null
        val title = name.substring(0, match.range.first)
        val showTitles = listOfNotNull(mediaResult.title, mediaResult.originalTitle)
        if (NamedSeasons.extraWords(title, showTitles).isEmpty()) return null
        val seasonNames = try {
            mediaProxyService.seasonNames(id)
        } catch (e: Exception) {
            logger.warn("no season names of {}: {}", id, e.message)
            return null
        }
        return NamedSeasons.seasonOf(title, showTitles, seasonNames)
    }

    private fun isUnsureMovie(mediaResult: MediaItem, extractedName: String) =
        mediaResult.type == MediaType.Movie && listOfNotNull(mediaResult.title, mediaResult.originalTitle).none {
            normalizeMovieTitle(it) == normalizeMovieTitle(extractedName)
        }

    /** The result of [suggestRename]: [targetPath] is relative to the library, null with the [problem] why there is none. */
    data class RenameSuggestion(
        val targetPath: String?, val mediaItem: MediaItem? = null, val isUnsure: Boolean = false, val problem: String? = null,
        /** The file is taken for a trailer, sample or other extra of the movie, those keep their name. */
        val isExtra: Boolean = false,
        /** The file is a subtitle whose language neither its path nor its text tells: it is named without one, that of a movie keeps its name. */
        val isSubtitleWithoutLanguage: Boolean = false,
    )

    /**
     * Identifies the file at [relativePath] of the library again, ignoring its remote media id, and tells where the
     * renaming would put it. Nothing is moved. The file doesn't need to be on a disk: empty stand-ins of it and of the
     * [siblingFiles] of its folder are enough, the names are all the renaming looks at. Only the language of a subtitle
     * may be in its text, which is read from [content] if there is one.
     */
    fun suggestRename(relativePath: String, siblingFiles: List<String> = emptyList(), content: File? = null): RenameSuggestion {
        val temporaryFolder = createTempDirectory("reidentify").toFile()
        try {
            // a category folder, so the folders above are never taken as the name of a show
            val library = File(temporaryFolder, "media")
            val file = File(library, relativePath)
            file.parentFile.mkdirs()
            file.createNewFile()
            siblingFiles.filter { '/' !in it && it != "." && it != ".." }.forEach { File(file.parentFile, it).createNewFile() }

            val identification = identify(file, skipFilesWithRemoteId = false, trustRemoteMediaId = false)
            identification.skipReason?.let { return RenameSuggestion(null, problem = "the renaming leaves this file alone: $it") }
            val mediaResult = identification.mediaResult
                ?: return RenameSuggestion(null, problem = "nothing found for [${identification.extractedName}]")
            if (mediaResult.type == MediaType.Movie && !isMovieFile(file)) {
                return RenameSuggestion(null, mediaResult, problem = "the renaming leaves this file alone: no movie file")
            }
            val subtitleLanguage = subtitleLanguage(file, mediaResult, content?.takeIf { it.isFile } ?: file)
            val ownTarget = LibraryPaths.getTargetFile(
                file, mediaResult, identification.extractedName, identification.season, identification.episode, library.absolutePath, subtitleLanguage
            )
            val target = if (file.extension.lowercase() !in subtitleExtensions) ownTarget
            else suggestNextToVideo(file, File(ownTarget), subtitleLanguage, library, realLibraryOf(content, relativePath)).path
            return RenameSuggestion(
                target.removePrefix(library.absolutePath + "/"), mediaResult, isUnsureMovie(mediaResult, identification.extractedName),
                isExtra = mediaResult.type == MediaType.Movie && FileAttributes.isMovieExtra(file, mediaResult.title),
                isSubtitleWithoutLanguage = file.extension.lowercase() in subtitleExtensions && subtitleLanguage == null &&
                        (mediaResult.type == MediaType.Movie || identification.episode != null),
            )
        } finally {
            temporaryFolder.deleteRecursively()
            mediaProxyService.saveCache()
        }
    }

    /** The library [content] is in, null if it isn't the file at [relativePath] of one. */
    private fun realLibraryOf(content: File?, relativePath: String): File? =
        content?.takeIf { it.path.endsWith("/$relativePath") }?.let { File(it.path.removeSuffix("/$relativePath")) }

    /**
     * [ownTarget], or the name of the video next to it: one of the stand-ins next to the [subtitle] in the temporary
     * [library] or one in the [realLibrary]. The path is one of the temporary library.
     */
    private fun suggestNextToVideo(subtitle: File, ownTarget: File, language: String?, library: File, realLibrary: File?): File {
        fun real(file: File) = realLibrary?.let { File(it, file.relativeTo(library).path) }
        val folder = ownTarget.parentFile
        val videos = (SubtitlePlacement.videosIn(folder) + real(folder)?.let { SubtitlePlacement.videosIn(it) }.orEmpty()
            .map { video -> File(folder, video.source.name).let { SubtitlePlacement.Video(it, it) } }).distinctBy { it.target }
        return SubtitlePlacement.nextToVideo(subtitle, ownTarget, language, videos)
            ?.takeIf { it == subtitle || !(it.exists() || real(it)?.exists() == true) } ?: ownTarget
    }

    /** Extras keep their name, so their text isn't read. [content] is the file to read, named like [file]. */
    private fun subtitleLanguage(file: File, mediaResult: MediaItem, content: File = file): String? = when {
        file.extension.lowercase() !in subtitleExtensions -> null
        mediaResult.type == MediaType.Movie && FileAttributes.isMovieExtra(file, mediaResult.title) -> FileAttributes.extractSubtitleLanguage(file)
        else -> FileAttributes.subtitleLanguage(file, isEpisode = mediaResult.type != MediaType.Movie, content)
    }

    private fun isInExtrasReleaseFolder(file: File) = file.parentFile?.name?.let { extrasReleaseFolderPattern.containsMatchIn(it) } == true &&
            !FileAttributes.isMovieInFolderWithExtras(file)

    /**
     * [assignedTargets] are the targets of this run, a test run reports the files which would collide as well. [videoMarks]
     * are the videos of this run by their unmarked target (without extension), with the number of their ".dupN" mark (0
     * for none), so their subtitles get the same one, [runVideos] those the subtitles are named like. True if a file was moved out of [path] (or a folder below it); a
     * folder which is empty afterwards is removed.
     */
    private fun processFilesFromDirectoryInternal(
        path: String, logWriter: BufferedWriter?, isTestRun: Boolean, basePath: String?, assignedTargets: MutableSet<String>,
        videoMarks: MutableMap<String, MutableList<VideoMark>>, runVideos: RunVideos, skipFilesWithRemoteId: Boolean, result: RunResult,
        /** The folder as a test run listed it before, its files are identified by the [lookahead]; null: listed and identified now. */
        listed: ListedFolder? = null, lookahead: Lookahead? = null,
    ): Boolean {
        var movedAny = false
        val timings = result.timings
        // the time of the folder's own files (listing, identifying, targets), not of its folders
        var folderNanos = 0L
        var filesOfFolder = 0
        val entries = if (listed != null) {
            folderNanos += listed.listingNanos
            listed.entries
        } else {
            val start = System.nanoTime()
            val listing = orderedListing(File(path))
            (System.nanoTime() - start).let { folderNanos += it; timings.add(RenameTimings.Phase.LISTING, it) }
            listing?.map { (file, isFile) -> ListedEntry(file, if (isFile) 0 else -1, null) }
        }
        result.currentFolder = File(path)
        entries?.let { entryList ->
            for (entry in entryList) {
                val file = entry.file
                if (entry.fileIndex >= 0) {
                    result.filesChecked++
                    filesOfFolder++
                    val fullName = file.absolutePath
                    val identified = lookahead?.get(entry.fileIndex) ?: identifyTimed(file, skipFilesWithRemoteId)
                    val identification = identified.identification
                    timings.add(RenameTimings.Phase.LOOKUPS, identified.lookupNanos)
                    timings.add(RenameTimings.Phase.NAMES, identified.nanos - identified.lookupNanos)
                    folderNanos += identified.nanos
                    val targetsStart = System.nanoTime()
                    val extractedName = identification.extractedName
                    val year = identification.year
                    val mediaResult = identification.mediaResult
                    if (identification.skipReason != null) {
                        // the season and episode are only read for the log
                        logWriter?.write("F:'$fullName'→'$extractedName'→'null' (Y: $year, S: ${identification.season}, E: ${identification.episode})  skipped, ${identification.skipReason}\n")
                        identification.nameWithLanguage?.let { target ->
                            if (target.exists() || !assignedTargets.add(target.absolutePath)) {
                                logWriter?.write("Not moved, target exists:\n'$file'\n'$target'\n")
                                result.collisions += Move(file, target)
                            } else if (move(file, target, isTestRun, logWriter, result)) movedAny = true
                        }
                        (System.nanoTime() - targetsStart).let { folderNanos += it; timings.add(RenameTimings.Phase.TARGETS, it) }
                        continue
                    }

                    val idString = mediaResult?.id ?: ""
                    val isSkippedMovieFile = mediaResult?.type == MediaType.Movie && !isMovieFile(file)
                    val isUnsureMovie = mediaResult != null && isUnsureMovie(mediaResult, extractedName)
                    val season by lazy { identification.season }
                    val episode by lazy { identification.episode }
                    val logLine by lazy {
                        "F:'$fullName'→'$extractedName'→'$mediaResult' (Y: $year, S: $season, E: $episode) $idString" +
                                if (isSkippedMovieFile) " skipped, no movie file" else if (isUnsureMovie) " unsure, title differs" else ""
                    }
                    if (mediaResult == null) result.unidentified += file
                    mediaResult?.takeUnless { isSkippedMovieFile }?.let {
                        // a subtitle needs its language, which has to stay the last part of the name; without one it is no subtitle of a video
                        val subtitleLanguage = subtitleLanguage(file, mediaResult)
                        val targetFile = LibraryPaths.getTargetFile(
                            file, mediaResult, extractedName, season, episode, basePath ?: settings.libraryPath, subtitleLanguage
                        )
                        // actual move
                        // Create the parent directories if they don't exist
                        val ownTarget = File(targetFile)
                        // a subtitle is named like its video, unless there is one already
                        val nextToVideo = if (file.extension.lowercase() in subtitleExtensions) runVideos.nextToVideo(file, ownTarget, subtitleLanguage) else null
                        var newFile = nextToVideo
                            ?.takeIf { it.toPath() == file.toPath() || !(it.exists() || assignedTargets.contains(it.absolutePath)) } ?: ownTarget
                        var isSameFile = file.toPath().equals(newFile.toPath())
                        if (isSameFile) assignedTargets.add(newFile.absolutePath)
                        // nothing is ever overwritten, neither a file of the library nor one moved before in this run, e.g.
                        // two editions of a movie, two releases of an episode or the same episode number from two notations
                        var isTargetTaken = !isSameFile && (newFile.exists() || !assignedTargets.add(newFile.absolutePath))
                        val canBeMarked = file.extension.lowercase() in videoExtensions || subtitleLanguage != null
                        val plain = newFile
                        val isVideo = file.extension.lowercase() in videoExtensions
                        fun isFree(candidate: File) = candidate.toPath() == file.toPath() || !(candidate.exists() || assignedTargets.contains(candidate.absolutePath))
                        var markNumber = 0
                        if (isTargetTaken && canBeMarked) {
                            // a video gets the first free "name.dup1.ext", so it carries the id and the duplicate run can compare it,
                            // its subtitles follow as "name.dup1.en.srt"; the next rename run moves them back to the plain name once that is free again
                            val numberOfVideo = if (subtitleLanguage != null) markOfVideo(videoMarks, file, plain, subtitleLanguage) else null
                            markNumber = when {
                                numberOfVideo == null -> generateSequence(1) { it + 1 }.first { isFree(duplicateTarget(plain, it, subtitleLanguage)) }
                                // the video kept the plain name, or the subtitle with its mark is there already
                                numberOfVideo == 0 || !isFree(duplicateTarget(plain, numberOfVideo, subtitleLanguage)) -> 0
                                else -> numberOfVideo
                            }
                            if (markNumber > 0) {
                                newFile = duplicateTarget(plain, markNumber, subtitleLanguage)
                                isSameFile = file.toPath().equals(newFile.toPath())
                                assignedTargets.add(newFile.absolutePath)
                                isTargetTaken = false
                            }
                        }
                        if (isVideo && !isTargetTaken) {
                            runVideos.add(file, plain, newFile)
                            videoMarks.getOrPut(File(plain.parentFile, plain.nameWithoutExtension).path) { mutableListOf() }.add(VideoMark(file, markNumber))
                        }
                        if (isTargetTaken) {
                            logWriter?.write("Not moved, target exists:\n'$file'\n'$newFile'\n")
                            result.collisions += Move(file, newFile)
                        } else if (!isSameFile && move(file, newFile, isTestRun, logWriter, result)) {
                            movedAny = true
                        }
                    }
                    logWriter?.write(logLine + "\n")
                    (System.nanoTime() - targetsStart).let { folderNanos += it; timings.add(RenameTimings.Phase.TARGETS, it) }
                } else {
                    val movedInSubfolder = processFilesFromDirectoryInternal(
                        file.absolutePath, logWriter, isTestRun, basePath, assignedTargets, videoMarks, runVideos, skipFilesWithRemoteId, result, entry.folder, lookahead
                    )
                    if (movedInSubfolder) {
                        movedAny = true
                        // only folders the run emptied, not the category and letter folders of the library ("Series-Shows/B")
                        if (!isCategoryOrLetterFolder(file, basePath) && file.listFiles()?.isEmpty() == true && file.delete()) logWriter?.write("Removed empty folder '$file'\n")
                    }
                    logger.debug("Processed directory: {}", file)
                }
            }
        }
        if (filesOfFolder > 0) timings.folderDone(File(path), filesOfFolder, folderNanos)
        return movedAny
    }

    /** Moves [file] to [target], in a test run it is only noted. True if it was moved. */
    private fun move(file: File, target: File, isTestRun: Boolean, logWriter: BufferedWriter?, result: RunResult): Boolean {
        if (isTestRun) {
            logWriter?.write("Would move:\n'$file'\n'$target'\n")
            result.moves += Move(file, target)
            return false
        }
        target.parentFile?.mkdirs()
        return try {
            file.toPath().moveTo(target.toPath(), overwrite = false)
            result.moves += Move(file, target)
            logWriter?.write("Moved:\n'$file'\n'$target'\n")
            true
        } catch (e: Exception) {
            logger.error("Error moving file [{}]: {}", file, e.message)
            result.failed += Move(file, target)
            logWriter?.write("Failed to move:\n'$file'\n'$target'\n")
            false
        }
    }

    /** A video of a rename run and the number of the ".dupN" mark of its target, 0 for none. */
    private class VideoMark(val source: File, val number: Int)

    /**
     * The mark of the video of the [subtitle] whose unmarked target is [plain], null if this run has not seen it: a video
     * of the same folder with the same target, the one whose name the subtitle starts with if there are several.
     */
    private fun markOfVideo(videoMarks: Map<String, List<VideoMark>>, subtitle: File, plain: File, subtitleLanguage: String): Int? {
        val videoTarget = File(plain.parentFile, plain.nameWithoutExtension.removeSuffix(".$subtitleLanguage")).path
        val candidates = videoMarks[videoTarget].orEmpty().filter { it.source.parentFile == subtitle.parentFile }
        val byName = candidates.filter { subtitle.name.startsWith(it.source.nameWithoutExtension + ".") }.maxByOrNull { it.source.name.length }
        return (byName ?: candidates.singleOrNull())?.number
    }

    private fun duplicateTarget(target: File, number: Int, subtitleLanguage: String? = null): File {
        val name = target.nameWithoutExtension.removeSuffix(subtitleLanguage?.let { ".$it" } ?: "")
        return File(target.parentFile, name + ".dup$number" + (subtitleLanguage?.let { ".$it" } ?: "") + "." + target.extension)
    }

    private fun isCategoryOrLetterFolder(folder: File, basePath: String?): Boolean {
        val library = basePath?.let { File(it).absoluteFile.toPath() } ?: return false
        val path = folder.absoluteFile.toPath()
        return path.startsWith(library) && library.relativize(path).nameCount <= 2
    }
}
