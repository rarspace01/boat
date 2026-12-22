package boat.search

import java.util.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import java.util.stream.Collectors
import boat.releases.ReleaseNames
import boat.releases.SeasonRelease
import boat.releases.TorrentType

/** How well a release fits a search, and the releases which are filtered out or rated down. */
object TorrentRating {
    private val badQualityRegex: Regex =
        Regex("(telesync|telecine|hdcam|tscam|\\.cam\\.| cam |cam-rip|camrip|tsrip|hqcam|hdts|hd-ts|\\.hdtc\\.|\\.ts\\.|\\[ts\\]|pdvd|predvdrip|workprint|hd ts)")

    /**
     * AI upscales of old releases ("Kiru Fu Hgamot 2004 4K.Ai.mkv"): a bootleg of a lower quality source, so they come
     * after the real releases but are not filtered, they might be all there is. "AI" must be a word of its own.
     */
    private val aiUpscaleRegex: Regex = Regex("(?<![a-z0-9])ai(?![a-z0-9])|upscal|esrgan|topaz")
    private val aiWordRegex: Regex = Regex("(?<![a-z0-9])a\\.?i\\.?(?![a-z0-9])")
    const val AI_UPSCALE_RATING_FACTOR = 0.1

    /** A release of another year than the selected title is probably another title of the same name. */
    const val YEAR_MISMATCH_RATING_FACTOR = 0.3

    /**
     * Full Blu-ray and DVD discs ("Movie.2010.COMPLETE.BLURAY-GRP", BDMV folders, BD25/BD50/BD66/BD100, DVD5/DVD9, DVDR,
     * VIDEO_TS folders, ISO images): the whole disc with menus and extras, far bigger than a release of the movie, and the library takes only the movie file of
     * it. They come after the real releases but are not filtered, they might be all there is.
     */
    private val fullDiscRegex: Regex = Regex(
        "complete[ ._-]*(?:(?:uhd|4k)[ ._-]*)?blu-?ray|(?<![a-z0-9])(?:bdmv|bd[ ._-]?(?:25|50|66|100)|full[ ._-]?bd|(?:bd|blu-?ray|uhd)[ ._-]?iso|iso|" +
            "dvd[ ._-]?[59]|dvd[ ._-]?r|video[ ._-]ts|(?:full|complete)[ ._-]*dvd)(?![a-z0-9])"
    )
    const val FULL_DISC_RATING_FACTOR = 0.1

    /**
     * A release far too small for what its name says ("Title.S01E02.1080p" of 3 MB) is mostly a fake, e.g. a program
     * named like the release. It comes after the real releases but is not filtered, it might be all there is.
     */
    const val TOO_SMALL_RATING_FACTOR = 0.1

    /**
     * A season pack whose files miss aired episodes ([boat.releases.SeasonRelease.missingEpisodes]) comes after the
     * complete ones but is not filtered, it might be all there is and it has the other episodes.
     */
    const val INCOMPLETE_SEASON_RATING_FACTOR = 0.3

    /** What a release name says it is, for the size it should at least have ([minimumSizeInMB]). */
    internal enum class ReleaseKind { EPISODE, SEASON, MOVIE }

    /**
     * The least size in MB of a release, by its resolution: far below what even small x265 releases have (a 20
     * minute episode in 480p has about 60 MB), so only clear outliers are rated down.
     */
    private val minimumSizesInMB = mapOf(
        ReleaseKind.EPISODE to Triple(30.0, 80.0, 300.0),
        ReleaseKind.SEASON to Triple(90.0, 240.0, 900.0),
        ReleaseKind.MOVIE to Triple(150.0, 400.0, 1500.0),
    )
    private val uhdRegex = Regex("(?<![a-z0-9])(?:2160p|4k|uhd)(?![a-z0-9])")
    private val fullHdRegex = Regex("(?<![a-z0-9])1080[pi](?![a-z0-9])")
    // "5x11", the episodes like "S05E11" are told by SeasonRelease
    private val crossEpisodeRegex = Regex("(?<![a-z0-9])[0-9]{1,2}x[0-9]{2,3}(?![a-z0-9])")
    private val seasonRangeRegex = Regex("(?<![a-z0-9])s[0-9]{1,2}[ ._]*-[ ._]*s?[0-9]{1,2}(?![a-z0-9])")

    const val SIZE_UPPER_LIMIT = 15000.0
    const val SEED_RATIO_UPPER_LIMIT = 5.0

    private val anyYearRegex = ".*[1-2][09][0-9][0-9].*".toRegex()

    /** The search string of the last rating, a search rates all its torrents against the same one. */
    @Volatile
    private var lastSearchWords: Pair<String, List<String>>? = null

    private fun searchWordsOf(searchName: String): List<String> {
        lastSearchWords?.takeIf { it.first == searchName }?.let { return it.second }
        // double spaces would make empty words, which every name contains
        return ReleaseNames.getNormalizedTorrentStringWithSpaces(searchName).split(" ").filter { it.isNotEmpty() }
            .also { lastSearchWords = searchName to it }
    }

    /**
     * A copy of the hit with its rating.
     *
     * [isCachedUsable]: a hoster which has the torrent cached can also take it (traffic), only then the cache stands in
     * for the seeders. Otherwise it is rated by its seeders like any other torrent.
     *
     * [mediaYear] is the year of the selected movie or series: a year in the name of the release which is that one
     * (or the one before or after, the databases and the releases differ by one) rates better, another year rates far
     * worse (a remake or an older series of the same title). No year in the name is neither.
     */
    fun evaluateRating(
        torrent: SearchHit, searchName: String, isCachedUsable: Boolean = torrent.cached.isNotEmpty(), mediaYear: Int? = null
    ): SearchHit {
        var debugAdditional = ""
        var isVerified = false
        var torrentName = torrent.name
        var additionalRating = 0.0
        if (torrentName.isBlank()) {
            torrentName = ""
        }
        val normalizedTorrentName = ReleaseNames.getNormalizedTorrentString(torrentName)
        val normalizedTorrentNameWithSpaces = ReleaseNames.getNormalizedTorrentStringWithSpaces(torrentName)

        //check individual words
        val searchWords = searchWordsOf(searchName)
        val torrentWords = normalizedTorrentNameWithSpaces.split(" ").dropLastWhile { it.isEmpty() }
        val torrentWordCount = torrentWords.size
        val matches = AtomicInteger()
        searchWords.forEach(Consumer { searchWord: String? ->
            if (normalizedTorrentName.contains(searchWord!!)) {
                matches.getAndIncrement()
            }
        })
        val matchedScoreOfTorrent = matches.get().toDouble() / torrentWordCount.toDouble()
        val matchedScoreOfSearch = matches.get().toDouble() / searchWords.size.toDouble()

        // bonus for year in torrentName, the selected one if it is known
        val yearMatch = yearMatchOf(torrentName, mediaYear)
        if (if (mediaYear == null) normalizedTorrentNameWithSpaces.matches(anyYearRegex) else yearMatch == YearMatch.MATCH) {
            additionalRating += 0.5
            debugAdditional += "📅"
        }

        // calc first range
        val mathSize = Math.min(torrent.sizeInMB, SIZE_UPPER_LIMIT) / SIZE_UPPER_LIMIT
        val isRemux = torrentName.lowercase().contains("remux")
        if (isRemux) {
            debugAdditional += "♻"
        }
        val sizeRating = mathSize * (if (isRemux) 0.5 else 1.0)
        // calculate seeder ratio
        val seedRatio: Double
        seedRatio = if (torrent.leecher > 0) {
            torrent.seeder.toDouble() / torrent.leecher.toDouble()
        } else {
            torrent.seeder.toDouble()
        }
        val seedRatioOptimized: Double
        seedRatioOptimized = if (torrent.seeder >= 1 && torrent.seeder <= 3) {
            1.0 / Math.max(torrent.leecher, 1)
        } else {
            seedRatio
        }
        // if movie or Series patter +1
        val name = torrent.name
        val typeOfMedia = ReleaseNames.determineTypeOfMedia(ReleaseNames.prepareTorrentName(name))
        if (TorrentType.MOVIES == typeOfMedia || TorrentType.SERIES_SHOWS == typeOfMedia) {
            additionalRating += 1.0
            debugAdditional += "🎬"
        }
        if (torrent.isVerified) {
            additionalRating += 0.25
            debugAdditional += "✅"
        }
        val videoCodec = VideoCodec.of(torrentName)
        additionalRating += (videoCodec ?: VideoCodec.DEFAULT).rating
        debugAdditional += "🎞" + (videoCodec?.name ?: "?")
        val speedRating: Double
        var speedMultiplier = 0.5
        if (torrent.statsVerified) {
            speedMultiplier = 1.0
            debugAdditional += "☑️"
        }
        if (torrent.cached.isNotEmpty()) {
            debugAdditional += String.format(
                "⚡(%s)",
                torrent.cached.stream().map { s: String -> s[0] }.collect(Collectors.toList())
            )
        }
        if (torrent.cached.isNotEmpty() && isCachedUsable) {
            speedRating = 2.0
            speedMultiplier = 1.0
        } else if (seedRatio > 1.0) {
            speedRating = seedRatioOptimized.coerceAtMost(SEED_RATIO_UPPER_LIMIT) / SEED_RATIO_UPPER_LIMIT
        } else if (torrent.seeder == 1) {
            speedRating = seedRatioOptimized / 10.0
            speedMultiplier = speedRating
        } else {
            speedRating = seedRatioOptimized
        }

        // searchRatingNew Calc
        var searchRating =
            matchedScoreOfSearch * speedMultiplier * (matchedScoreOfTorrent + sizeRating + speedRating + additionalRating)
        if (isAiUpscale(torrentName, searchName)) {
            searchRating *= AI_UPSCALE_RATING_FACTOR
            debugAdditional += "🤖"
        }
        if (isFullDisc(torrentName)) {
            searchRating *= FULL_DISC_RATING_FACTOR
            debugAdditional += "💿"
        }
        if (isTooSmall(torrentName, torrent.sizeInMB)) {
            searchRating *= TOO_SMALL_RATING_FACTOR
            debugAdditional += "🪶"
        }
        if (yearMatch == YearMatch.MISMATCH) {
            searchRating *= YEAR_MISMATCH_RATING_FACTOR
            debugAdditional += "📅❌"
        }
        val debugRating = String.format(
            "🔍%.2f * 📶%.2f * (🔦%.2f + 📦%.2f + 🚄%.2f (%.2f) + 🧮%.2f - %s)",
            matchedScoreOfSearch,
            speedMultiplier,
            matchedScoreOfTorrent,
            sizeRating,
            speedRating,
            seedRatioOptimized,
            additionalRating,
            debugAdditional
        )
        return torrent.copy(searchRating = searchRating, debugRating = debugRating)
    }

    /**
     * The [torrents] rated down by [INCOMPLETE_SEASON_RATING_FACTOR] if [missingEpisodesOf] tells episodes they miss,
     * sorted by the rating again ([TorrentComparator]). Only known once the hosters listed the files, so after
     * [evaluateRating], and with the aired episodes of the series.
     */
    fun withIncompleteSeasonPenalty(torrents: List<SearchHit>, missingEpisodesOf: (SearchHit) -> List<Int>?): List<SearchHit> {
        var penalized = false
        val rated = torrents.map { torrent ->
            if (missingEpisodesOf(torrent).isNullOrEmpty()) torrent else {
                penalized = true
                torrent.copy(
                    searchRating = torrent.searchRating * INCOMPLETE_SEASON_RATING_FACTOR,
                    debugRating = (torrent.debugRating + " * 🧩%.2f".format(Locale.ROOT, INCOMPLETE_SEASON_RATING_FACTOR)).trim(),
                )
            }
        }
        // the order of the search stays as it was if nothing changed
        return if (penalized) rated.sortedWith(TorrentComparator) else rated
    }

    enum class YearMatch { MATCH, MISMATCH, UNKNOWN }

    // where the season or the episode starts, a year behind it is the one of the season, not of the show
    private val seasonMarker = "(?i)(?<![a-z0-9])(?:s\\d{1,2}(?:e\\d{1,4})?|e\\d{2,4}|season|staffel)(?![a-z0-9])".toRegex()

    // not "1920x1080" or "2000kbps"
    private val yearToken = "(?<![0-9a-zA-Z])((?:19|20)\\d{2})(?![0-9a-zA-Z])".toRegex()

    /**
     * The years in the title part of a release name, the part in front of the season or episode ("Nuk.Bogabo.2011.S01E05"
     * has 2011, "Nuk.Bogabo.S01.2019" none). A range ("1999-2001") has both.
     */
    fun releaseYears(name: String): List<Int> {
        val titlePart = name.substring(0, seasonMarker.find(name)?.range?.first ?: name.length)
        val latest = java.time.Year.now().value + 1
        return yearToken.findAll(titlePart).map { it.groupValues[1].toInt() }.filter { it <= latest }.toList()
    }

    /** Whether the year of a release is the one of the selected title, [YearMatch.UNKNOWN] if either is not known. */
    fun yearMatchOf(releaseName: String, mediaYear: Int?): YearMatch {
        if (mediaYear == null) return YearMatch.UNKNOWN
        val years = releaseYears(releaseName)
        return when {
            years.isEmpty() -> YearMatch.UNKNOWN
            years.any { kotlin.math.abs(it - mediaYear) <= 1 } -> YearMatch.MATCH
            else -> YearMatch.MISMATCH
        }
    }

    /**
     * Adult releases carry "XXX" as a tag after their title. The movies "xXx" (2002, 2005, 2017) start with it, so
     * when the search itself is for "xxx", torrents named after the movie are kept. Those without the tag are told by
     * [explicitWordsRegex], unless the search has such a word itself.
     */
    fun isExplicitContent(torrent: SearchHit, searchName: String): Boolean {
        val torrentNameLowerCased = torrent.name.lowercase(Locale.getDefault())
        if (torrentNameLowerCased.contains("porn") || torrentNameLowerCased.contains("sluts")) return true
        val searchNameLowerCased = searchName.lowercase(Locale.getDefault())
        if (torrentNameLowerCased.contains(explicitWordsRegex) && !searchNameLowerCased.contains(explicitWordsRegex)) return true
        if (!torrentNameLowerCased.contains("xxx")) return false
        val isSearchForXxx = searchNameLowerCased.contains(xxxWordRegex)
        return !(isSearchForXxx && torrentNameLowerCased.contains(startsWithXxxWordRegex))
    }

    // whole words, and only studios whose name is hardly in the name of another movie (not "Vixen" or "Private")
    private val explicitWordsRegex = Regex(
        "(?<![a-z0-9])(?:slut|evil[ ._-]?angel|brazzers|bang[ ._-]?bros|naughty[ ._-]?america|reality[ ._-]?kings|" +
            "digital[ ._-]?playground|girlsway|mofos|team[ ._-]?skeet|tushy)(?![a-z0-9])"
    )

    private val xxxWordRegex = Regex("(?<![a-z0-9])xxx(?![a-z0-9])")
    // leading release groups like "[ETRG] " are skipped
    private val startsWithXxxWordRegex = Regex("^(?:\\W*\\[[^]]*])*\\W*xxx(?![a-z0-9])")

    /** Not if the search itself is about "AI" (A.I. Artificial Intelligence). */
    internal fun isAiUpscale(torrentName: String, searchName: String): Boolean =
        aiUpscaleRegex.containsMatchIn(torrentName.lowercase(Locale.ROOT)) && !aiWordRegex.containsMatchIn(searchName.lowercase(Locale.ROOT))

    internal fun isFullDisc(torrentName: String): Boolean = fullDiscRegex.containsMatchIn(torrentName.lowercase(Locale.ROOT))

    /**
     * What the release name says it is: episodes ("S01E02", "S01E02-E03" two, "5x11"), a season ("S01", "Season 1",
     * "S01-S03"), or a movie (a year and nothing of a series). Null if the name doesn't tell.
     */
    internal fun releaseKindOf(torrentName: String): Pair<ReleaseKind, Int>? {
        val lowerCased = torrentName.lowercase(Locale.ROOT)
        val episodes = SeasonRelease.episodesOf(torrentName)
        return when {
            episodes.isNotEmpty() -> ReleaseKind.EPISODE to episodes.size
            crossEpisodeRegex.containsMatchIn(lowerCased) -> ReleaseKind.EPISODE to 1
            SeasonRelease.seasonOf(torrentName) != null || seasonRangeRegex.containsMatchIn(lowerCased) -> ReleaseKind.SEASON to 1
            releaseYears(torrentName).isNotEmpty() && ReleaseNames.determineTypeOfMedia(ReleaseNames.prepareTorrentName(torrentName)) != TorrentType.SERIES_SHOWS ->
                ReleaseKind.MOVIE to 1
            else -> null
        }
    }

    /** The least size in MB a release of this name should have, null if the name doesn't tell what it is. */
    internal fun minimumSizeInMB(torrentName: String): Double? {
        val (kind, count) = releaseKindOf(torrentName) ?: return null
        val (base, fullHd, uhd) = minimumSizesInMB.getValue(kind)
        val lowerCased = torrentName.lowercase(Locale.ROOT)
        val minimum = when {
            uhdRegex.containsMatchIn(lowerCased) -> uhd
            fullHdRegex.containsMatchIn(lowerCased) -> fullHd
            else -> base
        }
        return minimum * count
    }

    /** Far too small for what its name says, see [TOO_SMALL_RATING_FACTOR]. An unknown size (0) tells nothing. */
    internal fun isTooSmall(torrentName: String, sizeInMB: Double): Boolean {
        if (sizeInMB <= 0) return false
        return minimumSizeInMB(torrentName)?.let { sizeInMB < it } ?: false
    }

    private fun isBadQualityName(torrentNameLowerCased: String) =
        torrentNameLowerCased.contains(badQualityRegex)

    /**
     * Explicit content depends on the search, it is filtered by [TorrentSearchEngineService] with [isExplicitContent].
     */
    fun isValidTorrent(torrent: SearchHit): Boolean {
        return !isBadQualityName(torrent.name.lowercase(Locale.getDefault())) && torrent.sizeInMB > 0 && torrent.magnetUri.isNotBlank()
    }
}
