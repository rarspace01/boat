package boat.rename

import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import boat.rename.FileAttributes.videoExtensions
import java.io.File
import java.time.LocalDate

/** The episodes of a series which have aired, [OnlineAiredEpisodes] asks TVDB. */
fun interface AiredEpisodes {
    /**
     * The episodes (season to episode, no specials) of the series [remoteMediaId] (`tvdb-123` or `tmdb-123`) which have
     * aired by [today], null if the database doesn't know the series or doesn't answer.
     */
    fun of(remoteMediaId: String, today: LocalDate): Set<Pair<Int, Int>>?
}

/**
 * The aired order of TVDB, which the renaming follows. A TMDB series is looked up by its TVDB id, TMDB numbers the
 * seasons of some series differently. An episode without an air date is not out yet (TBA).
 */
class OnlineAiredEpisodes(
    private val theMovieDataBaseService: TheMovieDataBaseService,
    private val theTVDBService: TheTVDBService,
) : AiredEpisodes {
    override fun of(remoteMediaId: String, today: LocalDate): Set<Pair<Int, Int>>? {
        val (provider, id) = idPattern.matchEntire(remoteMediaId.trim())?.destructured ?: return null
        val tvdbId = if (provider.lowercase() == "tvdb") id else theMovieDataBaseService.tvdbIdOfSeries(id) ?: return null
        return theTVDBService.episodeNumberTable(tvdbId)
            .filter { episode -> episode.aired?.let { !it.isAfter(today) } == true }
            .map { it.season to it.episode }.toSet()
            .ifEmpty { null }
    }

    private companion object {
        val idPattern = "\\{?(tmdb|tvdb)-(\\d+)}?".toRegex(RegexOption.IGNORE_CASE)
    }
}

/**
 * Whether the folder of a series in the library has all episodes which have aired: the episodes of its video files
 * (named `S01E02` or `S01E02-E03` by the renaming, extras folders and specials don't count) against those the database
 * of the id in the folder name knows. Nothing is changed.
 */
class EpisodeCompleteness(private val airedEpisodes: AiredEpisodes, private val today: () -> LocalDate = LocalDate::now) {

    /**
     * What was found for the show [folder]: [missing] are the aired episodes without a file by season, [extra] the
     * episodes with a file the database doesn't have (yet), [note] tells why the show couldn't be checked, if it couldn't.
     */
    data class ShowCheck(
        val folder: File,
        val remoteMediaId: String?,
        val aired: Int = 0,
        val present: Int = 0,
        val missing: Map<Int, List<Int>> = emptyMap(),
        val extra: Map<Int, List<Int>> = emptyMap(),
        val note: String? = null,
        /** How many episodes of each season have aired. */
        val airedBySeason: Map<Int, Int> = emptyMap(),
    ) {
        val isChecked get() = note == null
        val isComplete get() = isChecked && missing.isEmpty()
        val missingCount get() = missing.values.sumOf { it.size }

        /** Whether no aired episode of the [season] has a file. */
        fun missesWholeSeason(season: Int) = missing[season].orEmpty().size == airedBySeason[season]
    }

    fun check(folder: File): ShowCheck {
        val remoteMediaId = remoteMediaIdPattern.findAll(folder.name).lastOrNull()?.value?.trim('{', '}')
            ?: return ShowCheck(folder, null, note = "no id in the folder name, rename it first")
        val onDisk = episodesOnDisk(folder)
        val aired = try {
            airedEpisodes.of(remoteMediaId, today())
        } catch (_: Exception) {
            null
        } ?: return ShowCheck(folder, remoteMediaId, present = onDisk.size, note = "the database has no aired episodes for {$remoteMediaId}")
        return ShowCheck(
            folder, remoteMediaId, aired.size, onDisk.count { it in aired },
            missing = bySeason(aired - onDisk), extra = bySeason(onDisk - aired),
            airedBySeason = aired.groupingBy { it.first }.eachCount(),
        )
    }

    private fun bySeason(episodes: Set<Pair<Int, Int>>): Map<Int, List<Int>> =
        episodes.groupBy({ it.first }, { it.second }).mapValues { it.value.sorted() }.toSortedMap()

    companion object {
        private val episodePattern = "(?i)(?<![a-z0-9])S(\\d{1,2})E(\\d{1,4})((?:-?E\\d{1,4})*)(?![0-9])".toRegex()
        private val furtherEpisodePattern = "(?i)E(\\d{1,4})".toRegex()

        /** A double episode is at most this long, "S01E01-E99" is no range of 99 episodes. */
        private const val MAX_EPISODES_IN_ONE_FILE = 4

        /** The episodes (season to episode) of the video files below the show [folder], specials and extras left out. */
        fun episodesOnDisk(folder: File): Set<Pair<Int, Int>> =
            folder.walkTopDown()
                .onEnter { it == folder || !LibraryFolders.isExtrasContainer(it.name) }
                .filter { it.isFile && it.extension.lowercase() in videoExtensions }
                .flatMap { episodesOf(it.name) }
                .toSet()

        /** The episodes a file name holds: "S01E02" one, "S01E02-E03" and "S01E02E03" two, nothing for season 0. */
        internal fun episodesOf(fileName: String): List<Pair<Int, Int>> {
            val match = episodePattern.find(fileName) ?: return emptyList()
            val season = match.groupValues[1].toInt()
            if (season == 0) return emptyList()
            val first = match.groupValues[2].toInt()
            val last = furtherEpisodePattern.findAll(match.groupValues[3]).lastOrNull()?.groupValues?.get(1)?.toInt()
            val episodes = if (last != null && last > first && last - first < MAX_EPISODES_IN_ONE_FILE) first..last else first..first
            return episodes.map { season to it }
        }

        /** "E01-E03, E07" for the episodes 1, 2, 3 and 7. */
        fun episodeRanges(episodes: List<Int>): String {
            val ranges = mutableListOf<IntRange>()
            episodes.sorted().forEach { episode ->
                val last = ranges.lastOrNull()
                if (last != null && episode == last.last + 1) ranges[ranges.size - 1] = last.first..episode else ranges += episode..episode
            }
            return ranges.joinToString(", ") { range ->
                if (range.first == range.last) "E%02d".format(range.first) else "E%02d-E%02d".format(range.first, range.last)
            }
        }
    }
}
