package boat.reencode

import boat.releases.ReleaseResolution
import boat.releases.SeasonRelease
import boat.releases.TorrentType
import boat.rename.DuplicateCleaner
import boat.rename.FileAttributes
import boat.rename.LibraryFolders
import boat.rename.LibraryPaths
import boat.rename.remoteMediaIdPattern
import java.io.File

/**
 * The movies and episodes the library only has in a low quality (below Full HD), from what the re-encode analysis read
 * ([ReencodeAnalysisService]). The picture counts, not the name of the file, and like in the duplicate cleanup a cropped
 * 1920x800 is 1080p ([DuplicateCleaner.resolutionClassOf]). Of several versions the best one counts.
 */
object LowQuality {

    /**
     * What is downloaded again as one entry of the queue: a movie, an episode, or a whole [season] ([episode] is null) if
     * all of its episodes in the library are of low quality (below the height asked for).
     */
    data class Wanted(
        /** With the brackets, "{tvdb-1}". */
        val mediaId: String,
        val title: String,
        val year: Int?,
        val isSeries: Boolean,
        val season: Int?,
        val episode: Int?,
        /** The resolution classes of its videos, 480 to 720. */
        val heights: IntRange,
        /** How many episodes a season has in the library, 1 for a movie or an episode. */
        val videos: Int,
    ) {
        /** Tells it apart from the others in the form of the page, e.g. "series-tvdb-1-S2E3". */
        val key: String = (if (isSeries) "series-" else "movie-") + mediaId.trim('{', '}').lowercase() +
            (season?.let { "-S$it" } ?: "") + (episode?.let { "E$it" } ?: "")
    }

    /** What is of low quality of a show (or the one movie). */
    data class Group(val category: String, val name: String, val folder: String, val wanted: List<Wanted>)

    /**
     * [unidentified] are the files of low quality which can't be queued: without an id of TMDB/TVDB in their path, or
     * episodes whose name doesn't tell their number (also the specials). [unread] is how many files tell no resolution.
     */
    data class Result(val groups: List<Group>, val unidentified: List<String>, val unread: Int) {
        val wanted: List<Wanted> get() = groups.flatMap { it.wanted }
    }

    private class Video(val file: AnalysedFile, val height: Int?) {
        fun isBelow(limit: Int): Boolean = height != null && height < limit
    }

    private val yearPattern = "^(.+?) \\(((?:19|20)[0-9]{2})\\)$".toRegex()

    /**
     * What is only there [below] this resolution class. With a lower one than Full HD a season is only one entry if all of
     * its episodes are below that, otherwise just the episodes which are.
     */
    fun of(files: Collection<AnalysedFile>, below: Int = ReleaseResolution.FULL_HD): Result {
        val videos = files.filterNot { isExtra(it.relativePath) }.map { file ->
            Video(file, file.streams?.let { DuplicateCleaner.resolutionClassOf(it.toVideoInfo()) }?.takeIf { it > 0 })
        }
        val unidentified = mutableListOf<String>()
        val groups = videos.groupBy { it.file.relativePath.substringBefore('/') to idOf(it.file.relativePath) }.flatMap { (key, ofTheId) ->
            val (category, mediaId) = key
            if (mediaId == null) {
                unidentified += ofTheId.filter { it.isBelow(below) }.map { it.file.relativePath }
                emptyList()
            } else if (category == TorrentType.SERIES_SHOWS.type) {
                val (named, others) = ofTheId.partition { episodesOf(it).isNotEmpty() }
                unidentified += others.filter { it.isBelow(below) }.map { it.file.relativePath }
                listOfNotNull(series(mediaId, named, below))
            } else {
                listOfNotNull(movie(mediaId, ofTheId, below))
            }
        }
        return Result(
            groups.sortedWith(compareBy<Group> { it.category }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }),
            unidentified.sortedBy { it.lowercase() },
            videos.count { it.height == null },
        )
    }

    private fun movie(mediaId: String, videos: List<Video>, below: Int): Group? {
        // a file which couldn't be read may be the better version, one part of a movie is as good as the other
        val height = bestHeight(videos)?.takeIf { it < below } ?: return null
        val path = videos.first().file.relativePath
        val (title, year) = titleOf(path)
        if (title.isEmpty()) return null
        val movie = Wanted(mediaId, title, year, isSeries = false, season = null, episode = null, height..height, videos = 1)
        return Group(path.substringBefore('/'), nameOf(title, year), ReencodeEstimate.groupFolder(path), listOf(movie))
    }

    private fun series(mediaId: String, videos: List<Video>, below: Int): Group? {
        // a double episode holds both
        val versions = videos.flatMap { video -> episodesOf(video).map { it to video } }.groupBy({ it.first }, { it.second })
        val path = videos.firstOrNull()?.file?.relativePath ?: return null
        val title = remoteMediaIdPattern.replace(segmentWithId(path), "").trim().ifEmpty { return null }
        val wanted = versions.entries.groupBy { it.key.first }.toSortedMap().flatMap { (season, episodes) ->
            val low = episodes.mapNotNull { (key, files) -> bestHeight(files)?.takeIf { it < below }?.let { key.second to it } }
                .sortedBy { it.first }
            fun item(episode: Int?, heights: List<Int>) =
                Wanted(mediaId, title, null, isSeries = true, season, episode, heights.min()..heights.max(), heights.size)
            // one episode is no season yet, e.g. the first of a running one
            if (low.size > 1 && low.size == episodes.size) listOf(item(null, low.map { it.second }))
            else low.map { (episode, height) -> item(episode, listOf(height)) }
        }
        if (wanted.isEmpty()) return null
        return Group(path.substringBefore('/'), title, ReencodeEstimate.groupFolder(path), wanted)
    }

    /** The height of the best version, null if one couldn't be read: that one may be better. */
    private fun bestHeight(versions: List<Video>): Int? =
        if (versions.any { it.height == null }) null else versions.maxOfOrNull { it.height!! }

    private fun episodesOf(video: Video): List<Pair<Int, Int>> = SeasonRelease.episodesOf(video.file.relativePath.substringAfterLast('/'))

    private fun isExtra(relativePath: String): Boolean {
        val folders = relativePath.split('/').dropLast(1)
        // only below the folder of the title, a show can be called like an extras folder
        if (folders.drop(3).any { it == LibraryPaths.otherExtrasFolder || LibraryFolders.isExtrasContainer(it) }) return true
        // a sample or trailer next to the movie, the title itself may have such a word
        return folders.firstOrNull() == TorrentType.MOVIES.type && FileAttributes.isMovieExtra(File(relativePath), titleOf(relativePath).first)
    }

    private fun idOf(relativePath: String): String? = remoteMediaIdPattern.findAll(relativePath).lastOrNull()?.value?.lowercase()

    /** The folder or file name of [relativePath] which has the id, the file name without its extension if none has. */
    private fun segmentWithId(relativePath: String): String =
        relativePath.split('/').lastOrNull { remoteMediaIdPattern.containsMatchIn(it) } ?: relativePath.substringAfterLast('/').substringBeforeLast('.')

    /** The title and the year in front of the id, "Title (2020) {tmdb-1}.720p.mkv". */
    private fun titleOf(relativePath: String): Pair<String, Int?> {
        val segment = segmentWithId(relativePath)
        val name = (remoteMediaIdPattern.find(segment)?.let { segment.substring(0, it.range.first) } ?: segment).trim()
        val match = yearPattern.matchEntire(name) ?: return name to null
        return match.groupValues[1] to match.groupValues[2].toInt()
    }

    private fun nameOf(title: String, year: Int?) = title + (year?.let { " ($it)" } ?: "")
}
