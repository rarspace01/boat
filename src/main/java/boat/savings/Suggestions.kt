package boat.savings

import boat.releases.ReleaseResolution
import boat.releases.SeasonRelease
import boat.rename.DuplicateCleaner
import boat.releases.VideoBitrates
import boat.rename.VideoInfo
import boat.search.SearchHit
import boat.search.TorrentRating
import boat.search.VideoCodec
import java.util.Locale

/** A release which would take less space than what the library has. */
data class Suggestion(
    val name: String,
    val uri: String,
    /** Of the whole torrent. */
    val sizeBytes: Long,
    /** What the library would have less, only of the episodes it replaces. */
    val savedBytes: Long,
    val height: Int,
    /** The quality against the files of the library by the bitrates and codecs, in percent. Rough. */
    val qualityPercent: Int?,
    /** The episodes it replaces, none for a movie. */
    val episodes: List<Int> = emptyList(),
    val isPack: Boolean = false,
    val cached: Boolean = false,
    val seeders: Int = 0,
    /** Why to look at it twice, null if nothing speaks against it. */
    val warning: String? = null,
) {
    /** Tells it apart from the others of its title in the form of the page. */
    val key: String get() = SearchHit.of(uri).torrentId
}

/** A video of the library as ffprobe read it, with the length used for the releases: the official one, else its own. */
data class ExaminedVideo(val video: LibraryVideo, val info: VideoInfo, val officialSeconds: Double? = null) {
    val seconds: Double get() = officialSeconds ?: info.durationSeconds ?: 0.0
    val resolutionClass: Int get() = DuplicateCleaner.resolutionClassOf(info)

    /** Whether its length is off the official one like the duplicate cleanup sees it: another cut, or not complete. */
    val hasOtherLength: Boolean
        get() = officialSeconds != null && info.durationSeconds?.let { it !in officialSeconds * (1 - DuplicateCleaner.RUNTIME_SHORTER)..officialSeconds * (1 + DuplicateCleaner.RUNTIME_LONGER) } == true

    fun describe(): String = listOfNotNull(
        "%.1f GB".format(Locale.ROOT, video.sizeBytes / 1e9), resolutionClass.takeIf { it > 0 }?.let { "${it}p" }, info.codec,
        SavingsOptions.videoBitrateOf(info)?.let { "%.1f Mbit/s".format(Locale.ROOT, it / 1e6) },
    ).joinToString(", ")
}

/**
 * Which of the releases a search found are smaller and still good enough, the ones which save the most first. Of a series
 * the cached ones come first, then the more efficient codec, then the saving, like the queue takes them (`SeriesRanking`).
 * At [SavingsOptions.isAnyQuality] the codec also comes first for movies, and one which is less efficient than the old isn't suggested.
 */
object Suggestions {
    const val MAX_PER_SEARCH = 10

    /** The releases of a movie or of an episode, for the one [video] they replace. */
    fun forVideo(hits: List<SearchHit>, video: ExaminedVideo, searchString: String, year: Int?, options: SavingsOptions): List<Suggestion> =
        hits.filter { options.isAcceptable(it, searchString) }.mapNotNull { hit ->
            suggestion(hit, listOf(video), hit.sizeInBytes, options, otherYear(hit, year))?.copy(isPack = false)
        }.best(options)

    /**
     * The packs of a season, for the [videos] of it they replace. Of a pack only the episodes the library has count: the
     * episodes it holds by its files, else [seasonEpisodes] of them.
     */
    fun forSeason(
        hits: List<SearchHit>, videos: List<ExaminedVideo>, season: Int, seasonEpisodes: Int, searchString: String, year: Int?, options: SavingsOptions,
    ): List<Suggestion> = hits.filter { options.isAcceptable(it, searchString) }.mapNotNull { hit ->
        val held = SeasonRelease.episodesInFiles(hit.fileNames, season)
        val replaced = if (held == null) videos else videos.filter { video -> video.video.episodes.all { it in held } }
        val missing = (videos - replaced.toSet()).flatMap { it.video.episodes }
        // the episodes it holds take about the same size each
        val count = maxOf(held?.size ?: seasonEpisodes, 1)
        val newBytes = hit.sizeInBytes / count * replaced.sumOf { it.video.episodes.size }
        val warning = if (missing.isEmpty()) null else "doesn't have ${SeasonRelease.episodeRangesText(missing)}"
        suggestion(hit, replaced, newBytes, options, warning ?: otherYear(hit, year))
    }.best(options)

    private fun suggestion(hit: SearchHit, replaced: List<ExaminedVideo>, newBytes: Long, options: SavingsOptions, warning: String?): Suggestion? {
        val oldBytes = replaced.sumOf { it.video.sizeBytes }
        val seconds = replaced.sumOf { it.seconds }
        if (replaced.isEmpty() || newBytes <= 0 || !options.isWorthIt(oldBytes, newBytes)) return null
        // the duplicate cleanup would keep the old one
        if (options.isAnyQuality && replaced.any { VideoBitrates.efficiency(it.info.codec) < VideoBitrates.efficiency(SavingsOptions.codecOf(hit.releaseName)) }) return null
        if (!options.hasEnoughBitrate(hit.releaseName, newBytes, seconds)) return null
        return Suggestion(
            hit.releaseName, hit.magnetUri, hit.sizeInBytes, oldBytes - newBytes, ReleaseResolution.heightOf(hit.releaseName) ?: 0,
            qualityPercent(hit, replaced, newBytes, seconds), replaced.flatMap { it.video.episodes }.sorted(), isPack = true,
            cached = hit.cached.isNotEmpty(), seeders = hit.seeder.coerceAtLeast(0), warning = warning,
        )
    }

    private fun qualityPercent(hit: SearchHit, replaced: List<ExaminedVideo>, newBytes: Long, seconds: Double): Int? {
        val now = replaced.map { (SavingsOptions.videoBitrateOf(it.info) ?: return null) / VideoBitrates.efficiency(it.info.codec) }.average()
        val then = (newBytes * 8 / seconds - SavingsOptions.SOUND_BITRATE) / VideoBitrates.efficiency(SavingsOptions.codecOf(hit.releaseName))
        return if (now > 0) (then / now * 100).toInt() else null
    }

    private fun otherYear(hit: SearchHit, year: Int?): String? =
        if (isOfAnotherYear(hit.releaseName, year)) "another year, probably another title" else null

    private fun isOfAnotherYear(name: String, year: Int?) = TorrentRating.yearMatchOf(name, year) == TorrentRating.YearMatch.MISMATCH

    /** Whether the [pack] is worth more than its [videos] one by one: of the right title, with at least half of the episodes. */
    fun isPackEnough(pack: Suggestion, videos: List<ExaminedVideo>, year: Int?): Boolean =
        !isOfAnotherYear(pack.name, year) && pack.episodes.size * 2 >= videos.sumOf { it.video.episodes.size }

    private fun List<Suggestion>.best(options: SavingsOptions) = sortedWith(
        compareBy<Suggestion> { it.warning != null }
            .thenBy { it.episodes.isNotEmpty() && !it.cached }
            .thenBy { if (it.episodes.isEmpty() && !options.isAnyQuality) 0 else VideoCodec.rankOf(it.name) }
            .thenByDescending { it.savedBytes }
    ).take(MAX_PER_SEARCH)
}
