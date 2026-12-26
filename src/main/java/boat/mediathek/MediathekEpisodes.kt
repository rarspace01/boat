package boat.mediathek

import boat.media.TheTVDBService.EpisodeTitle
import kotlin.math.abs

/**
 * Which episodes of TVDB the programmes of a series are. The broadcasters number them on their own: a series can have
 * 39 seasons at the broadcaster and a single one with 112 episodes at TVDB, which the library follows.
 *
 * Within a season of the broadcaster the episodes of TVDB go on without a gap. So one episode with the same title tells
 * where the season starts, and with that all of its episodes, also those whose title is written differently or is there
 * twice. Nothing is guessed: if the titles of a season contradict each other its episodes stay without one.
 */
object MediathekEpisodes {

    /** The [entries] in their order, each with its episode of the [episodes] of TVDB, null if it isn't certain. */
    fun assign(entries: List<MediathekEntry>, episodes: List<EpisodeTitle>): List<Pair<MediathekEntry, EpisodeTitle?>> {
        val aired = episodes.filter { it.season > 0 }.distinctBy { it.season to it.episode }.sortedWith(compareBy({ it.season }, { it.episode }))
        val indicesByTitle = HashMap<String, MutableSet<Int>>()
        aired.forEachIndexed { index, episode ->
            episode.names.map(MediathekTitles::key).filter { it.isNotEmpty() }.forEach { indicesByTitle.getOrPut(it) { sortedSetOf() } += index }
        }
        // a year in the title rules out the other episodes of the same title
        val sameTitle: (MediathekEntry) -> Set<Int> = { entry ->
            indicesByTitle[MediathekTitles.key(entry.title)].orEmpty().filter { index ->
                val year = aired[index].aired?.year
                entry.firstShown == null || year == null || abs(year - entry.firstShown) <= 1
            }.toSet()
        }
        val starts = startsOfSeasons(entries.filter { it.season != null && it.episode != null }, aired, sameTitle)
        return entries.map { entry ->
            val index = if (entry.season != null && entry.episode != null) {
                starts[entry.season]?.let { start -> (start + entry.episode - 1).takeIf { it >= start && aired.getOrNull(it)?.season == aired[start].season } }
            } else {
                sameTitle(entry).singleOrNull()
            }
            entry to index?.let { aired[it] }
        }
    }

    /** The index in [aired] of the first episode of each season of the broadcaster, without the uncertain ones. */
    private fun startsOfSeasons(numbered: List<MediathekEntry>, aired: List<EpisodeTitle>, sameTitle: (MediathekEntry) -> Set<Int>): Map<Int, Int> {
        /** Where a season can start by its titles, and how many of its episodes say so. */
        class Season(val possible: Set<Int>, val support: Int)

        val seasons = numbered.groupBy { it.season!! }.mapValues { (_, entries) ->
            val possibleByEpisode = entries.groupBy { it.episode!! }.mapNotNull { (episode, sameEpisode) ->
                sameEpisode.flatMap(sameTitle).map { it - episode + 1 }.filter { it >= 0 }.toSet().ifEmpty { null }
            }
            Season(possibleByEpisode.reduceOrNull { all, next -> all intersect next }.orEmpty(), possibleByEpisode.size)
        }.filterValues { it.possible.isNotEmpty() }

        // the same numbers as TVDB has are the first choice, "Folge 1" is the title of an episode in every season
        val certain = seasons.mapNotNull { (number, season) ->
            val asNumbered = aired.indexOfFirst { it.season == number && it.episode == 1 }
            (season.possible.singleOrNull() ?: asNumbered.takeIf { it in season.possible })?.let { number to it }
        }.toMap()
        // later seasons start later: of two which contradict each other the one with fewer titles is wrong
        val rising = certain.filter { (number, start) ->
            certain.none { (other, otherStart) ->
                other != number && (other < number) != (otherStart < start) && seasons.getValue(other).support >= seasons.getValue(number).support
            }
        }
        // a title which is there twice belongs between the seasons around it
        val between = (seasons - certain.keys).mapNotNull { (number, season) ->
            val after = rising.filterKeys { it < number }.values.maxOrNull() ?: -1
            val before = rising.filterKeys { it > number }.values.minOrNull() ?: Int.MAX_VALUE
            season.possible.singleOrNull { it in (after + 1)..<before }?.let { number to it }
        }
        return rising + between
    }
}
