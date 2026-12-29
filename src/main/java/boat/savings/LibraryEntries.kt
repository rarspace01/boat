package boat.savings

import boat.library.CloudFileService.RemoteFile
import boat.releases.SeasonRelease
import boat.releases.TorrentType
import boat.rename.DuplicateCleaner
import boat.rename.FileAttributes
import boat.rename.LibraryTitles
import java.io.File

/** A video of the library, [path] below its root. [episodes] of the season it holds, none for a movie. */
data class LibraryVideo(val path: String, val sizeBytes: Long, val episodes: List<Int> = emptyList())

/** What is searched as one: a movie, or a season of a series with the episodes the library has. */
data class LibraryEntry(
    /** With the brackets, "{tvdb-1}". */
    val mediaId: String, val title: String, val year: Int?, val season: Int?, val videos: List<LibraryVideo>,
) {
    val isSeries: Boolean get() = season != null
    val sizeBytes: Long = videos.sumOf { it.sizeBytes }

    /** "movie-tmdb-1", "series-tvdb-1-S2" */
    val id: String = (if (season != null) "series-" else "movie-") + mediaId.trim('{', '}').lowercase() + (season?.let { "-S$it" } ?: "")
}

/** The movies and seasons of the library by its listing alone, nothing is read. */
object LibraryEntries {

    /**
     * The entries of the [files] (paths below the library root), the largest first. Left out are files without an id of
     * TMDB/TVDB, extras, specials, and what is there more than once: the duplicate cleanup decides that first, e.g. after the download of
     * a smaller version. That also leaves out a movie in parts.
     */
    fun of(files: Collection<RemoteFile>): List<LibraryEntry> {
        val videos = files.filter { it.size > 0 && it.path.substringAfterLast('.').lowercase() in FileAttributes.videoExtensions && !LibraryTitles.isInExtrasFolder(it.path) }
        val (series, others) = videos.partition { it.path.startsWith(TorrentType.SERIES_SHOWS.type + "/") }
        val movies = others.filter { it.path.startsWith(TorrentType.MOVIES.type + "/") && DuplicateCleaner.duplicateKey(File(it.path)) != null }
        return (moviesOf(movies) + seasonsOf(series)).sortedByDescending { it.sizeBytes }
    }

    private fun moviesOf(files: List<RemoteFile>): List<LibraryEntry> =
        files.groupBy { LibraryTitles.idOf(it.path) }.mapNotNull { (id, versions) ->
            val file = versions.singleOrNull() ?: return@mapNotNull null
            val (title, year) = LibraryTitles.titleOf(file.path)
            if (id == null || title.isBlank()) null else LibraryEntry(id, title, year, null, listOf(LibraryVideo(file.path, file.size)))
        }

    private fun seasonsOf(files: List<RemoteFile>): List<LibraryEntry> {
        val episodes = files.mapNotNull { file ->
            val id = LibraryTitles.idOf(file.path) ?: return@mapNotNull null
            val held = SeasonRelease.episodesOf(file.path.substringAfterLast('/')).ifEmpty { return@mapNotNull null }
            Triple(id, held.first().first, LibraryVideo(file.path, file.size, held.map { it.second }))
        }
        return episodes.groupBy({ it.first to it.second }, { it.third }).mapNotNull { (key, videos) ->
            val copies = videos.flatMap { it.episodes }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            val single = videos.filter { video -> video.episodes.none { it in copies } }.sortedBy { it.episodes.first() }
            val title = single.firstOrNull()?.let { LibraryTitles.titleOf(it.path) } ?: return@mapNotNull null
            if (title.first.isBlank()) null else LibraryEntry(key.first, title.first, title.second, key.second, single)
        }
    }
}
