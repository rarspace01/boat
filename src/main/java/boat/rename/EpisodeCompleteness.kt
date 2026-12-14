package boat.rename

import boat.media.MediaItem
import boat.media.MediaType
import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import boat.releases.SeasonRelease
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

        /**
         * The missing episodes as entries of the queue, with the id of the folder so the queue checks the library for
         * the episode and not for the series. A whole season which is missing and over (a later season has aired) is one
         * entry, for a season pack; the episodes of the others each one, a season still airing has no pack yet.
         */
        fun missingMediaItems(): List<MediaItem> {
            val id = remoteMediaId?.let { "{$it}" } ?: return emptyList()
            val title = remoteMediaIdPattern.replace(folder.name, "").trim().ifEmpty { return emptyList() }
            val lastSeason = airedBySeason.keys.maxOrNull()
            fun item(season: Int, episode: Int?) = MediaItem(title, type = MediaType.Series, id = id, season = season, episode = episode)
            return missing.flatMap { (season, episodes) ->
                if (missesWholeSeason(season) && lastSeason != null && season < lastSeason) listOf(item(season, null))
                else episodes.map { item(season, it) }
            }
        }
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
        /** The episodes (season to episode) of the video files below the show [folder], specials and extras left out. */
        fun episodesOnDisk(folder: File): Set<Pair<Int, Int>> =
            folder.walkTopDown()
                .onEnter { it == folder || !LibraryFolders.isExtrasContainer(it.name) }
                .filter { it.isFile && it.extension.lowercase() in videoExtensions }
                .flatMap { SeasonRelease.episodesOf(it.name) }
                .toSet()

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
