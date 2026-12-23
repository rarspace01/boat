package boat.rename

import boat.media.MediaItem
import boat.media.MediaType
import boat.rename.FileAttributes.videoExtensions
import boat.releases.SeasonRelease
import boat.releases.TorrentType
import java.time.LocalDate

/**
 * The titles of the library as a text file, to queue them again if the library is lost: one line for each movie and for
 * each series with the seasons the library has. The queue takes each season on its own. Titles without an id of TMDB/TVDB are left out.
 *
 * ```
 * # a comment
 * Movie | {tmdb-1} | Title (2020)
 * Series | {tvdb-2} | S01-S03, S05 | Title
 * Series | {tvdb-3} | all | Title
 * ```
 *
 * The title is last, so a `|` in it does no harm. The type is needed as the same TMDB number is a movie and a series.
 */
object LibraryBackup {
    /** What the queue takes as one entry. A series without a [season] is wanted as a whole, no file of it tells its season. */
    data class Entry(val type: MediaType, val mediaId: String, val name: String, val season: Int? = null) {
        /** As the queue takes it. */
        fun toMediaItem(): MediaItem {
            // the year of a series is part of its name in the library, like for the missing episodes
            val (title, year) = if (type == MediaType.Movie) LibraryTitles.splitYear(name) else name to null
            return MediaItem(title, year = year, type = type, id = mediaId, season = season)
        }

        /** Whether [other] is the same title, and the same season unless one of them is the whole series. */
        fun overlaps(other: Entry): Boolean =
            type == other.type && mediaId == other.mediaId && (season == null || other.season == null || season == other.season)
    }

    /** What a backup file has, [unreadable] are the lines which are no entry. */
    data class Parsed(val entries: List<Entry>, val unreadable: List<String>)

    private const val ALL = "all"

    private val movieLinePattern = "Movie\\s*\\|\\s*(\\{(?:tmdb|tvdb)-[0-9]+})\\s*\\|\\s*(.+)".toRegex(RegexOption.IGNORE_CASE)
    private val seriesLinePattern =
        "Series\\s*\\|\\s*(\\{(?:tmdb|tvdb)-[0-9]+})\\s*\\|\\s*(all|S[0-9]{1,2}(?:\\s*[-,]\\s*S[0-9]{1,2})*)\\s*\\|\\s*(.+)".toRegex(RegexOption.IGNORE_CASE)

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
            append("# ${movies.size} movies, ${series.map { it.mediaId }.distinct().size} series with ${series.count { it.season != null }} seasons\n")
            movies.forEach { append("${it.type} | ${it.mediaId} | ${it.name}\n") }
            series.groupBy { it.mediaId }.forEach { (id, ofTheSeries) ->
                append("${MediaType.Series} | $id | ${seasonsText(ofTheSeries.mapNotNull { it.season })} | ${ofTheSeries.first().name}\n")
            }
        }
    }

    /** "S01-S03, S05", "all" without a season. */
    private fun seasonsText(seasons: List<Int>): String {
        val ranges = mutableListOf<IntRange>()
        seasons.distinct().sorted().forEach { season ->
            val last = ranges.lastOrNull()
            if (last != null && last.last + 1 == season) ranges[ranges.lastIndex] = last.first..season else ranges += season..season
        }
        return ranges.joinToString(", ") { "S%02d".format(it.first) + if (it.last > it.first) "-S%02d".format(it.last) else "" }.ifEmpty { ALL }
    }

    /** Null if there is a range which is none or no season but the specials. */
    private fun seasonsOfText(text: String): List<Int?>? {
        if (text.equals(ALL, ignoreCase = true)) return listOf(null)
        val seasons = text.split(',').flatMap { part ->
            val ends = part.split('-').map { it.trim().drop(1).toInt() }
            if (ends.size > 2 || ends.first() > ends.last()) return null
            ends.first()..ends.last()
        }
        return seasons.filter { it > 0 }.distinct().ifEmpty { null }
    }

    /** Reads the file [textOf] wrote, which may have been edited meanwhile. Each entry only once. */
    fun parse(text: String): Parsed {
        // some editors write a byte order mark in front
        val lines = text.removePrefix("\uFEFF").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        val parsed = lines.map { it to entriesOfLine(it) }
        return Parsed(
            parsed.flatMap { it.second }.distinctBy { Triple(it.type, it.mediaId, it.season) },
            parsed.filter { it.second.isEmpty() }.map { it.first },
        )
    }

    /** Empty for anything else, also for a title which has only its id as name ([nameOf]): the queue searches by the title. */
    private fun entriesOfLine(line: String): List<Entry> {
        val entries = movieLinePattern.matchEntire(line)?.destructured?.let { (id, name) -> listOf(Entry(MediaType.Movie, id.lowercase(), name)) }
            ?: seriesLinePattern.matchEntire(line)?.destructured?.let { (id, seasons, name) ->
                seasonsOfText(seasons)?.map { Entry(MediaType.Series, id.lowercase(), name, it) }
            }
        return entries.orEmpty().filterNot { it.name.equals(it.mediaId, ignoreCase = true) }
    }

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
