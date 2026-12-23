package boat.subtitles

/**
 * What a video of the library is to OpenSubtitles, for the search by id: the id in its folder name
 * ("Name (2020) {tmdb-123}", "Name {tvdb-456}") and, for an episode, the season and episode of its file name ("S01E02").
 * OpenSubtitles knows no TVDB ids, a TVDB series is asked for there by its IMDb id ([seriesImdbId], from TheTVDB), Subvault
 * by the TVDB id.
 */
object SubtitleQueries {
    private val ID = Regex("""\{(tmdb|tvdb)-(\d+)}""", RegexOption.IGNORE_CASE)
    private val EPISODE = Regex("""(?i)(?<![a-z0-9])s(\d{1,3})[ ._-]?e(\d{1,4})(?![0-9])""")

    /** The id of the title of [relativePath] as its database knows it, e.g. "{tvdb-456}": of its file name or of the closest folder. */
    fun titleId(relativePath: String): String? = relativePath.replace('\\', '/').split('/').asReversed()
        .firstNotNullOfOrNull { ID.find(it) }?.value?.lowercase()

    /** Null if the path has no id, or a TVDB id without an episode (a movie of TheTVDB). */
    fun of(relativePath: String, seriesImdbId: (String) -> String?): SubtitleQuery? {
        val folders = relativePath.replace('\\', '/').split('/').dropLast(1)
        // the closest folder with an id, a series folder holds the season folders
        val (provider, id) = folders.asReversed().firstNotNullOfOrNull { ID.find(it) }?.destructured ?: return null
        val number = id.toLongOrNull() ?: return null
        val episode = EPISODE.find(relativePath.substringAfterLast('/'))?.destructured
            ?.let { (season, episode) -> season.toInt() to episode.toInt() }
        return when {
            provider.equals("tmdb", ignoreCase = true) && episode == null -> SubtitleQuery.Movie(number)
            provider.equals("tmdb", ignoreCase = true) -> SubtitleQuery.EpisodeByTmdb(number, episode!!.first, episode.second)
            episode == null -> null
            else -> SubtitleQuery.EpisodeByTvdb(number, episode.first, episode.second, seriesImdbId("tvdb-$id"))
        }
    }

    private val TOKEN = Regex("""[a-z0-9]+""")

    /** The parts of a release name which tell a release apart (the source, the resolution, the group, ...). */
    private val SOURCES = setOf("web", "webrip", "webdl", "bluray", "bdrip", "brrip", "hdtv", "dvdrip", "remux", "hdrip")
    private val RESOLUTIONS = setOf("480p", "576p", "720p", "1080p", "2160p", "4k")

    private fun tokens(name: String): List<String> = TOKEN.findAll(name.lowercase().replace("web-dl", "webdl")).map { it.value }.toList()

    /**
     * How alike the release of a subtitle and the file name of the video are: the same release group counts most (it
     * cut the file), then the same source (web, bluray, hdtv) and resolution, then the other words in common. The best
     * candidate for syncing is the one most likely made for the same cut.
     */
    fun similarity(videoName: String, release: String?): Int {
        if (release.isNullOrBlank()) return 0
        val video = tokens(videoName.substringBeforeLast('.'))
        val subtitle = tokens(release)
        if (video.isEmpty() || subtitle.isEmpty()) return 0
        val common = video.toSet() intersect subtitle.toSet()
        val groupBonus = if (video.last() == subtitle.last() && video.last() !in SOURCES && video.last() !in RESOLUTIONS) 10 else 0
        val sourceBonus = 4 * common.count { it in SOURCES }
        val resolutionBonus = 2 * common.count { it in RESOLUTIONS }
        return groupBonus + sourceBonus + resolutionBonus + common.size
    }

    /**
     * The subtitles found by id, the best candidate for syncing to the video [videoName] first: the release most like
     * the video ([similarity]), then the ones without the sounds written out, then the ones downloaded most. Forced
     * ones and those without a file are left out.
     */
    fun rankedById(matches: List<SubtitleMatch>, videoName: String): List<SubtitleMatch> =
        matches.filter { !it.foreignPartsOnly && it.downloadable }
            .sortedWith(
                compareByDescending<SubtitleMatch> { similarity(videoName, it.release) }
                    .thenBy { it.hearingImpaired }
                    .thenByDescending { it.downloadCount }
            )
}
