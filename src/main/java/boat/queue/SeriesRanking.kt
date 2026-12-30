package boat.queue

import boat.core.LoggerDelegate
import boat.media.MediaProxyService
import boat.releases.QualityLevel
import boat.releases.ReleaseResolution
import boat.releases.SeasonRelease
import boat.releases.SmallestFirst
import boat.releases.VideoBitrates
import boat.search.SearchHit
import boat.search.TorrentRating
import boat.search.VideoCodec

/**
 * Which release of a season (or an episode) of a series is the best one, for the queue and the search page. Unlike the
 * rating of the search ([TorrentRating]), which prefers a high bitrate, a series should take little space: the smallest
 * complete release with at least the bitrate of [QualityLevel.SMALL], see [bestFirst].
 */
class SeriesRanking(private val mediaProxyService: MediaProxyService) {

    /** What the databases know of a season, both empty if they don't know it or can't be asked: then the usual length is assumed. */
    data class Season(val number: Int, val aired: List<Int> = emptyList(), val minutes: Map<Int, Int> = emptyMap()) {
        /** How long the [episodes] are, all aired ones if null. One of unknown length is as long as the others. */
        internal fun secondsOf(episodes: Collection<Int>?): Double {
            val known = minutes.filterValues { it > 0 }
            val usual = if (known.isEmpty()) USUAL_MINUTES else known.values.average()
            val counted = episodes ?: aired
            if (counted.isEmpty()) return USUAL_EPISODES * usual * 60
            return counted.sumOf { known[it]?.toDouble() ?: usual } * 60
        }
    }

    /** Asks for the aired episodes and the lengths of [season] of the series [remoteMediaId]. */
    fun seasonOf(remoteMediaId: String?, season: Int): Season {
        if (remoteMediaId.isNullOrBlank()) return Season(season)
        fun <T> ask(what: String, lookup: () -> T?): T? = runCatching(lookup)
            .onFailure { logger.warn("couldn't get the {} of {} S{}: {}", what, remoteMediaId, season, it.message) }.getOrNull()
        return Season(
            season,
            ask("episodes") { mediaProxyService.airedEpisodes(remoteMediaId) }.orEmpty().filter { it.first == season }.map { it.second }.sorted(),
            ask("lengths") { mediaProxyService.episodeRuntimes(remoteMediaId, season) }.orEmpty(),
        )
    }

    companion object {
        private val logger by LoggerDelegate()
        private const val USUAL_MINUTES = 45.0
        private const val USUAL_EPISODES = 10

        /**
         * The [torrents] of the [season] ([episode] if they are of a single one), the best first:
         * 1. nothing speaks against it (a fake, a disc, a screener, an upscale, another [year]),
         * 2. no aired episode is known to be missing in a pack,
         * 3. it has the bitrate of [QualityLevel.SMALL] for its resolution, codec and length ([isGoodEnough]),
         * 4. at least 1080p, then the higher resolution. With a [minimumHeight] below that the lowest one,
         * 5. cached, of those a dubbed one last,
         * 6. a pack whose files prove that it is complete,
         * 7. the smallest, of about the same size the more efficient codec (AV1, HEVC, H.264), see [SmallestFirst].
         *
         * Those which aren't good enough stay in the order of the search: the smallest would be the worst of them.
         */
        fun bestFirst(
            torrents: List<SearchHit>, season: Season, episode: Int?, searchString: String, year: Int? = null, minimumHeight: Int? = null,
        ): List<SearchHit> {
            val doubtful = compareBy<Ranked> { isDoubtful(it.hit, searchString, year) }
                .thenBy { !it.missing.isNullOrEmpty() }
                .thenBy { !it.isGoodEnough }
            val best = compareBy<Ranked> { resolutionRank(it.hit, minimumHeight) }
                .thenBy { it.hit.cached.isEmpty() }
                .thenBy { it.hit.isDubbed }
                .thenBy { it.missing == null }
            val ranked = torrents.map { hit ->
                val missing = if (episode != null || season.aired.isEmpty()) null else SeasonRelease.missingEpisodes(hit.fileNames, season.number, season.aired)
                Ranked(hit, missing, isGoodEnough(hit, season, episode))
            }
            return SmallestFirst.grouped(ranked, doubtful.then { a, b -> if (a.isGoodEnough && b.isGoodEnough) best.compare(a, b) else 0 }).flatMap { group ->
                if (group.first().isGoodEnough) SmallestFirst.rankByCodec(group, { it.hit.sizeInMB }) { VideoCodec.ffprobeNameOf(it.hit.releaseName) } else group
            }.map { it.hit }
        }

        /** Something speaks against the release: a fake, a disc, a screener, an upscale or another year. */
        internal fun isDoubtful(hit: SearchHit, searchString: String, year: Int?): Boolean {
            val name = hit.releaseName
            return TorrentRating.isTooSmall(hit) || TorrentRating.isFullDisc(name) || TorrentRating.isEarlyRelease(name, searchString) ||
                TorrentRating.isAiUpscale(name, searchString) || TorrentRating.yearMatchOf(name, year) == TorrentRating.YearMatch.MISMATCH
        }

        /**
         * Whether the size gives enough bitrate for [QualityLevel.SMALL], with the sound. A pack is as long as the
         * episodes in its files, else as all aired ones. Not if the name tells no resolution or the size is unknown.
         */
        internal fun isGoodEnough(hit: SearchHit, season: Season, episode: Int?): Boolean {
            val name = hit.releaseName
            val height = ReleaseResolution.heightOf(name) ?: return false
            val episodes = if (episode == null) SeasonRelease.episodesInFiles(hit.fileNames, season.number)
            else SeasonRelease.episodesOf(name).filter { it.first == season.number }.map { it.second }.ifEmpty { listOf(episode) }
            val efficiency = VideoBitrates.efficiency(VideoCodec.ffprobeNameOf(name))
            val needed = VideoBitrates.needed(height * 16 / 9, height, efficiency, QualityLevel.SMALL.factor) + VideoBitrates.SOUND_BITRATE
            return hit.sizeInBytes * 8 / season.secondsOf(episodes) >= needed
        }

        private fun resolutionRank(hit: SearchHit, minimumHeight: Int?): Int {
            val height = ReleaseResolution.heightOf(hit.releaseName) ?: 0
            return if (minimumHeight != null && minimumHeight < ReleaseResolution.FULL_HD) height else -minOf(height, ReleaseResolution.FULL_HD)
        }

        /** [missing] is null if the files can't tell it. */
        private class Ranked(val hit: SearchHit, val missing: List<Int>?, val isGoodEnough: Boolean)
    }
}
