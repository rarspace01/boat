package boat.search

import java.util.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import java.util.stream.Collectors
import boat.releases.MediaExtensions
import boat.releases.QualityLevel
import boat.releases.ReleaseNames
import boat.releases.ReleaseResolution
import boat.releases.SeasonRelease
import boat.releases.TorrentType
import boat.releases.VideoBitrates

/** How well a release fits a search, and the releases which are filtered out or rated down. */
object TorrentRating {
    /**
     * Filmed in a cinema (cam, telesync), copied from the film reel (telecine) or an unfinished cut (workprint, PreDVD):
     * the tags which are hardly a word of a title, wherever they are in the name.
     */
    private val filmedTagRegex = Regex(
        "tele[ ._-]?(?:sync|cine)|(?:hd|hq)cam|camrip|workprint|\\.ts\\.|[\\[(](?:cam|ts|tc)[\\])]|" +
            "(?<![a-z0-9])(?:(?:(?:hd|hq)[ ._-]?(?:cam|ts|tc)|tscam)(?:[ ._-]?rip)?|camhd|(?:cam|ts|tc)[ ._-]?rip|" +
            "(?:p|pre[ ._-]?)dvd(?:[ ._-]?rip)?)(?:v?[0-9])?(?![a-z0-9])|" +
            // without a year the codec behind it tells the tag from the title
            "(?<=[a-z0-9][ ._-]{1,3})cam(?=[ ._-]+(?:[xh][ .]?26[45]|hevc|xvid|divx)(?![a-z0-9]))"
    )

    /** The short tags, which a title can have as a word: see [hasTag]. Not the VIDEO_TS of a disc. */
    private val filmedShortTagRegex = Regex("(?<![a-z0-9])(?<!(?:video|audio)[ ._-])(?:cam|ts)(?:v?[0-9])?(?![a-z0-9])")

    /** Telecine and workprint, but "TC" is also the theatrical cut of a Blu-ray: only without a [regularSourceRegex]. */
    private val filmedAmbiguousTagRegex = Regex("(?<![a-z0-9])(?:tc|wp)(?![a-z0-9])")
    private val regularSourceRegex = Regex(
        "(?<![a-z0-9])(?:blu-?ray|b[dr]-?rip|(?:bd)?remux|web(?:-?dl|-?rip)?|dvd-?rip|hdtv(?:rip)?|dvb(?:rip)?|1080i)(?![a-z0-9])"
    )

    /**
     * Screeners, region 5 and pay-per-view copies, hardcoded subtitles (HC) and a sound from the cinema (LiNE/LD, MD):
     * out before the real release, but not filmed. They come after the real releases but are not filtered, they might be
     * all there is.
     */
    private val screenerRegex = Regex("(?<![a-z0-9])(?:dvd|bd|br|web|hd)[ ._-]?(?:scr|screener)(?:rip)?(?![a-z0-9])")
    private val earlyShortTagRegex = Regex("(?<![a-z0-9])(?:scr|screener|r5|ppv[ ._-]?rip|hc|(?:ac3[ ._-]?)?(?:line|ld|md))(?![a-z0-9])")
    const val EARLY_RELEASE_RATING_FACTOR = 0.1

    // the year or the resolution with something in front of it, a name can start with a year as its title
    private val titleEndRegex = Regex("[a-z0-9].*?(?<![a-z0-9])(?:(?:19|20)[0-9]{2}|[0-9]{3,4}[pi]|4k|uhd)(?![a-z0-9])")
    private val nonAlphanumericRegex = Regex("[^\\p{L}\\p{N}]+")
    // "www.site.cam - Movie 2025"
    private val siteRegex = Regex("www\\.[^ \\])_]+\\.[a-z]{2,6}(?=[ \\])_]|$)")
    private val seriesRegex = Regex("(?<![a-z0-9])s[0-9]{1,2}(?:[ ._-]?e[0-9]{1,4})?(?![a-z0-9])")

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

    /** How good the picture of each resolution can be, for [sizeRatingOf]. */
    private val resolutionRatings = listOf(2160 to 1.0, ReleaseResolution.FULL_HD to 0.75, 720 to 0.5, 0 to 0.25)

    private const val UNWANTED_EPISODE_FACTOR = 0.25

    // the search doesn't know the lengths
    private const val MOVIE_SECONDS = 120 * 60.0
    private const val EPISODE_SECONDS = 45 * 60.0
    private const val EPISODES_OF_A_SEASON = 10

    /** So many times the bitrate of [QualityLevel.HIGH] are not too large yet, as the length is only assumed: a movie can take 3 hours. */
    const val OVERSIZE_TOLERANCE = 1.5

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
     *
     * [seasonEpisodes] is how many episodes the season of a pack has, if known ([episodesOfSeasons]).
     */
    fun evaluateRating(
        torrent: SearchHit, searchName: String, isCachedUsable: Boolean = torrent.cached.isNotEmpty(), mediaYear: Int? = null,
        seasonEpisodes: Int? = null,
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

        // an episode has the bitrate of its season in far less, so it only counts fully if an episode is searched
        val isUnwantedEpisode = releaseKindOf(torrentName)?.first == ReleaseKind.EPISODE && releaseKindOf(searchName)?.first != ReleaseKind.EPISODE
        val sizeRating = sizeRatingOf(torrent, seasonEpisodes) * (if (isUnwantedEpisode) UNWANTED_EPISODE_FACTOR else 1.0)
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
        if (isEarlyRelease(torrentName, searchName)) {
            searchRating *= EARLY_RELEASE_RATING_FACTOR
            debugAdditional += "📼"
        }
        if (isTooSmall(torrent)) {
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

    /**
     * What the size says of the quality, 0 to 1: the bitrate against the one [QualityLevel.HIGH] needs for the resolution and
     * codec of the name, so more than that is no better. A release which is larger by more than [OVERSIZE_TOLERANCE] (a remux)
     * is rated down again, the more the larger it is. A higher resolution can reach more ([resolutionRatings]).
     *
     * The length is assumed. Of a season pack without known episodes, or of a name which doesn't tell what it is, that is
     * too rough to call it too large.
     */
    internal fun sizeRatingOf(hit: SearchHit, seasonEpisodes: Int? = null): Double {
        val name = hit.releaseName
        val kind = releaseKindOf(name)
        val episodes = when (kind?.first) {
            ReleaseKind.EPISODE -> kind.second
            ReleaseKind.SEASON -> listedEpisodesOf(hit).size.takeIf { it > 0 } ?: seasonEpisodes?.takeUnless { hasSeveralSeasons(name) }
            else -> null
        }
        val seconds = if (kind?.first == ReleaseKind.EPISODE || kind?.first == ReleaseKind.SEASON) (episodes ?: EPISODES_OF_A_SEASON) * EPISODE_SECONDS else MOVIE_SECONDS
        // without a resolution the size decides: a large one is hardly SD, a small one gets little anyway
        val height = ReleaseResolution.heightOf(name) ?: ReleaseResolution.FULL_HD
        val codec = (VideoCodec.of(name) ?: VideoCodec.DEFAULT).ffprobeName
        val bitrate = hit.sizeInBytes * 8 / seconds - VideoBitrates.SOUND_BITRATE
        val quality = bitrate / VideoBitrates.needed(height * 16 / 9, height, VideoBitrates.efficiency(codec), QualityLevel.HIGH.factor)
        val isLengthKnown = kind?.first == ReleaseKind.MOVIE || episodes != null
        val rated = if (isLengthKnown && quality > OVERSIZE_TOLERANCE) OVERSIZE_TOLERANCE / quality else quality.coerceIn(0.0, 1.0)
        return rated * resolutionRatings.first { height >= it.first }.second
    }

    private fun hasSeveralSeasons(name: String) = seasonRangeRegex.containsMatchIn(name.lowercase(Locale.ROOT))

    private fun listedEpisodesOf(hit: SearchHit): Set<Pair<Int, Int>> =
        hit.fileNames.orEmpty().filter { MediaExtensions.isVideo(it) }.flatMap { SeasonRelease.episodesOf(it.substringAfterLast('/')) }.toSet()

    /** How many episodes each season has, by the packs of the [torrents] whose files a hoster listed: the most any of them has. */
    fun episodesOfSeasons(torrents: List<SearchHit>): Map<Int, Int> = torrents
        .flatMap { hit -> listedEpisodesOf(hit).groupingBy { it.first }.eachCount().entries }
        .groupBy({ it.key }, { it.value }).mapValues { (_, counts) -> counts.max() }
        // the files of single episodes tell nothing
        .filterValues { it > 1 }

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

    /** Not a file of a broadcaster: that is no fake, and its size is only an estimate. */
    fun isTooSmall(hit: SearchHit): Boolean = !hit.isFromBroadcaster && isTooSmall(hit.name, hit.sizeInMB)

    /**
     * The rated [torrents] in the order of the search results: releases of another year than the selected title last, even
     * the cached ones, then the cached ones first, of those the dubbed ones ([SearchHit.isDubbed]) last, each group by its rating.
     */
    fun bestFirst(torrents: List<SearchHit>, mediaYear: Int?): List<SearchHit> = torrents.sortedWith(
        compareBy<SearchHit> { yearMatchOf(it.name, mediaYear) == YearMatch.MISMATCH }
            .thenByDescending { it.cached.isNotEmpty() }.thenBy { it.isDubbed }.then(TorrentComparator)
    )

    /**
     * What a lowercase name says behind the title, from its year or resolution on. Empty if it has neither, or for a
     * series: those aren't filmed in a cinema, and the title of an episode is behind the year.
     */
    private fun releaseDetailsOf(lowerCased: String): String {
        if (seriesRegex.containsMatchIn(lowerCased)) return ""
        return titleEndRegex.find(lowerCased)?.let { lowerCased.substring(it.range.last + 1) } ?: ""
    }

    /**
     * Whether the [tag] is in the lowercase name as a tag, not as a word of the title: behind the title
     * ([releaseDetailsOf]) it is one, in front of that only if [searchName] (the title of the movie) doesn't have it.
     * A tag which could be a word of any title ([isTitleWord]) needs a [searchName] for that, and isn't looked for in the
     * title of an episode, which no search has.
     */
    private fun hasTag(tag: Regex, lowerCased: String, searchName: String, isTitleWord: Boolean): Boolean {
        if (tag.containsMatchIn(releaseDetailsOf(lowerCased))) return true
        val searchWords = wordsOf(searchName.lowercase(Locale.ROOT)).toSet()
        if (isTitleWord && (searchWords.isEmpty() || seriesRegex.containsMatchIn(lowerCased))) return false
        return tag.findAll(lowerCased.replace(siteRegex, " ")).any { match -> wordsOf(match.value).any { it !in searchWords } }
    }

    private fun wordsOf(text: String): List<String> = text.split(nonAlphanumericRegex).filter { it.isNotEmpty() }

    /** Filmed in a cinema or the like, see [filmedTagRegex] and [hasTag]. */
    internal fun isFilmed(torrentName: String, searchName: String = ""): Boolean {
        val isRegularSource = regularSourceRegex.containsMatchIn(torrentName.lowercase(Locale.ROOT))
        // ".ts" at the end is the extension of a transport stream (a recording), ".TS" mostly the tag
        val lowerCased = torrentName.removeSuffix(".ts").let { if (isRegularSource) it.removeSuffix(".TS") else it }.lowercase(Locale.ROOT)
        return hasTag(filmedTagRegex, lowerCased, searchName, isTitleWord = false) ||
            hasTag(filmedShortTagRegex, lowerCased, searchName, isTitleWord = true) ||
            (!isRegularSource && hasTag(filmedAmbiguousTagRegex, lowerCased, searchName, isTitleWord = true))
    }

    /** A screener or another early release which isn't filmed, see [EARLY_RELEASE_RATING_FACTOR] and [hasTag]. */
    internal fun isEarlyRelease(torrentName: String, searchName: String = ""): Boolean {
        val lowerCased = torrentName.lowercase(Locale.ROOT)
        return hasTag(screenerRegex, lowerCased, searchName, isTitleWord = false) ||
            hasTag(earlyShortTagRegex, lowerCased, searchName, isTitleWord = true)
    }

    /**
     * Explicit content depends on the search, it is filtered by [TorrentSearchEngineService] with [isExplicitContent].
     */
    fun isValidTorrent(torrent: SearchHit, searchName: String = ""): Boolean {
        return !isFilmed(torrent.name, searchName) && torrent.sizeInMB > 0 && torrent.magnetUri.isNotBlank()
    }
}
