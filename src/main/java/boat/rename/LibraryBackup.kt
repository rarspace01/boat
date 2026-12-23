package boat.rename

import boat.media.MediaType
import boat.rename.FileAttributes.videoExtensions
import boat.releases.SeasonRelease
import boat.releases.TorrentType
import java.time.LocalDate

/**
 * The titles of the library as a text file, to queue them again if the library is lost: one line for each movie and for
 * each season of a series, in the way the queue takes them. Titles without an id of TMDB/TVDB are left out.
 *
 * ```
 * # a comment
 * Movie | {tmdb-1} | Title (2020)
 * Series | {tvdb-2} | S01 | Title
 * Series | {tvdb-3} | all | Title
 * ```
 *
 * The title is last, so a `|` in it does no harm. The type is needed as the same TMDB number is a movie and a series.
 */
object LibraryBackup {
    /** One line of the backup. A series without a [season] is wanted as a whole, no file of it tells its season. */
    data class Entry(val type: MediaType, val mediaId: String, val name: String, val season: Int? = null)

    private val seasonFolderPattern = "Season ([0-9]{1,2})".toRegex(RegexOption.IGNORE_CASE)
    private val lineBreakPattern = "[\\s\\p{Cntrl}]+".toRegex()

    /** The entries for the [files] of the library, with paths relative to it: the movies first, then the series, by name. */
    fun entriesOf(files: Collection<String>): List<Entry> {
        val videos = files.filter { it.substringAfterLast('.').lowercase() in videoExtensions }
        val movies = titlesOf(videos, TorrentType.MOVIES).map { (id, paths) -> Entry(MediaType.Movie, id, nameOf(paths, id)) }
        val series = titlesOf(videos, TorrentType.SERIES_SHOWS).flatMap { (id, paths) ->
            val seasons = paths.flatMap(::seasonsOf).distinct().sorted()
            seasons.ifEmpty { listOf(null) }.map { Entry(MediaType.Series, id, nameOf(paths, id), it) }
        }
        val byName = compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.mediaId }.thenBy { it.season }
        return movies.sortedWith(byName) + series.sortedWith(byName)
    }

    /** The text file with the [entries], written on [date]. */
    fun textOf(entries: List<Entry>, date: LocalDate): String {
        val (movies, series) = entries.partition { it.type == MediaType.Movie }
        return buildString {
            append("# boat library backup, $date\n")
            append("# ${movies.size} movies, ${series.map { it.mediaId }.distinct().size} series with ${series.size} entries\n")
            entries.forEach { append(lineOf(it)).append('\n') }
        }
    }

    private fun lineOf(entry: Entry): String = listOfNotNull(
        entry.type.name,
        entry.mediaId,
        if (entry.type == MediaType.Series) entry.season?.let { "S%02d".format(it) } ?: "all" else null,
        entry.name,
    ).joinToString(" | ")

    private fun titlesOf(videos: List<String>, type: TorrentType): Map<String, List<String>> =
        videos.filter { it.startsWith("${type.type}/") }
            .mapNotNull { path -> LibraryTitles.idOf(path)?.let { it to path } }
            .groupBy({ it.first }, { it.second })

    /** The id if nothing is in front of it, a title is never lost for that. */
    private fun nameOf(paths: List<String>, id: String): String =
        paths.map { LibraryTitles.nameOf(it).replace(lineBreakPattern, " ") }.firstOrNull { it.isNotBlank() } ?: id

    /** The season of an episode, by its folder, otherwise by its name. None for specials and extras, the queue can't search them. */
    private fun seasonsOf(path: String): List<Int> {
        if (LibraryTitles.isInExtrasFolder(path)) return emptyList()
        val folder = path.split('/').dropLast(1).drop(3).firstNotNullOfOrNull { seasonFolderPattern.matchEntire(it) }
        val seasons = folder?.let { listOf(it.groupValues[1].toInt()) } ?: SeasonRelease.episodesOf(path.substringAfterLast('/')).map { it.first }
        return seasons.filter { it > 0 }
    }
}
