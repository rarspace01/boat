package boat.releases

/** Tells whether the name of a release says it is one whole season. */
object SeasonRelease {
    private const val SEASON = "(?<![a-z0-9])(?:S|Seasons?[ ._-]*)"

    // "S07", "Season 7", not the season of an episode like "S07E01"
    private val seasonPattern = "(?i)$SEASON([0-9]{1,2})(?![a-z0-9])".toRegex()

    // "S01-S07", "Seasons 1 to 7", "S07 - 13"
    private val rangePattern = "(?i)$SEASON[0-9]{1,2}[ ._]*(?:-|~|&|\\+|,|to|and)[ ._]*(?:S|Season[ ._]*)?[0-9]{1,2}(?![a-z0-9])".toRegex()

    private val episodePattern = "(?i)(?<![a-z0-9])(?:(?:S[0-9]{1,2}[ ._-]*)?(?:E|EP)[ ._]?|Episode[ ._]*)[0-9]{1,4}(?![a-z0-9])".toRegex()

    // "S01E02", "S01E02-E03", "S01E02E03"
    private val episodesPattern = "(?i)(?<![a-z0-9])S(\\d{1,2})E(\\d{1,4})((?:-?E\\d{1,4})*)(?![0-9])".toRegex()
    private val furtherEpisodePattern = "(?i)E(\\d{1,4})".toRegex()

    /** A double episode is at most this long, "S01E01-E99" is no range of 99 episodes. */
    private const val MAX_EPISODES_IN_ONE_FILE = 4

    /**
     * The episodes (season to episode) a file name holds: "S01E02" one, "S01E02-E03" and "S01E02E03" two, nothing
     * for season 0 (specials).
     */
    fun episodesOf(name: String): List<Pair<Int, Int>> {
        val match = episodesPattern.find(name) ?: return emptyList()
        val season = match.groupValues[1].toInt()
        if (season == 0) return emptyList()
        val first = match.groupValues[2].toInt()
        val last = furtherEpisodePattern.findAll(match.groupValues[3]).lastOrNull()?.groupValues?.get(1)?.toInt()
        val episodes = if (last != null && last > first && last - first < MAX_EPISODES_IN_ONE_FILE) first..last else first..first
        return episodes.map { season to it }
    }

    /**
     * The episodes of [season] which the video files of a season pack hold, by the names of the files. Null if the
     * [fileNames] are unknown (only a hoster which has the torrent cached lists them) or none of them names its episode,
     * then they can't tell.
     */
    fun episodesInFiles(fileNames: List<String>?, season: Int): Set<Int>? =
        fileNames.orEmpty().filter { MediaExtensions.isVideo(it) }
            .flatMap { episodesOf(it.substringAfterLast('/')) }
            .filter { it.first == season }.map { it.second }.toSet()
            .ifEmpty { null }

    /**
     * The [aired] episodes of [season] which a season pack with the [fileNames] doesn't have, empty if it has all of them,
     * null if its files can't tell ([episodesInFiles]).
     */
    fun missingEpisodes(fileNames: List<String>?, season: Int, aired: Collection<Int>): List<Int>? =
        episodesInFiles(fileNames, season)?.let { held -> aired.filter { it !in held }.distinct().sorted() }

    /** "E06-E09, E11", the [episodes] with the ones in a row as a range. */
    fun episodeRangesText(episodes: List<Int>): String {
        val ranges = mutableListOf<IntRange>()
        episodes.distinct().sorted().forEach { episode ->
            val last = ranges.lastOrNull()
            if (last != null && last.last + 1 == episode) ranges[ranges.lastIndex] = last.first..episode else ranges += episode..episode
        }
        return ranges.joinToString(", ") { range ->
            "E%02d".format(range.first) + if (range.last > range.first) "-E%02d".format(range.last) else ""
        }
    }

    /** The one season a release of a whole season names ("S07", "Season 7"), null for an episode, a range or none. */
    fun seasonOf(name: String): Int? {
        if (rangePattern.containsMatchIn(name) || episodePattern.containsMatchIn(name)) return null
        return seasonPattern.findAll(name).map { it.groupValues[1].toInt() }.toSet().singleOrNull()?.takeIf { it > 0 }
    }

    /** True if the file [name] holds this episode, alone ([isEpisode]) or in a double episode like "S01E02-E03". */
    fun holdsEpisode(name: String, season: Int, episode: Int): Boolean =
        isEpisode(name, season, episode) || (season to episode) in episodesOf(name)

    /** True if the name of a release says it is this one episode, "S05E11" or "5x11". */
    fun isEpisode(name: String, season: Int, episode: Int): Boolean =
        "(?i)(?<![a-z0-9])(?:S0*$season[ ._-]?E0*$episode|0*${season}x0*$episode)(?![0-9])".toRegex().containsMatchIn(name)

    // where the title of a release ends: "S05", "S05E11", "5x11", "Season", "Staffel"
    private val titleEndPattern = "(?i)(?<![a-z0-9])(?:S[0-9]{1,2}(?:[ ._-]?E[0-9]{1,4})?|[0-9]{1,2}x[0-9]{2,4}|Seasons?|Staffel)(?![a-z0-9])".toRegex()

    // what isn't the title: "[Group] Title (2019) [1080p] S01E01", "www.site.tld - Title S01E01"
    private val bracketPattern = "\\[[^\\]]*]|\\([^)]*\\)|\\{[^}]*}".toRegex()
    private val sitePrefixPattern = "(?i)^\\s*www\\.\\S+\\s+-\\s+".toRegex()

    // the releases and the databases differ in these: a year, the country of a remake, "and" for "&"
    private val optionalTitleWordPattern = "(?:19|20)[0-9]{2}|us|uk|au|nz|ca|and|[0-9]{3,4}[pi]".toRegex()

    /** Tags a release names after its title, besides those of `releasetags.txt`. */
    private val moreTagWords = setOf(
        "dubbed", "dub", "subbed", "sub", "subs", "multi", "dual", "repack", "rerip", "internal", "real", "uncut", "uncensored",
        "extended", "remux", "web", "hdtv", "x264", "x265", "hevc", "10bit", "hdr", "dv", "sdr", "eng", "english", "spanish", "japanese", "jap",
    )

    /**
     * The words of the tags (`releasetags.txt` and [moreTagWords]), "WEB-DL" is "web" and "dl". Only words with a letter:
     * "5.1" would make any number of a title a tag.
     */
    private val tagWords: Set<String> by lazy {
        (ReleaseTags.all.flatMap { words(it) } + moreTagWords).filter { word -> word.any { it.isLetter() } }.toSet()
    }

    /**
     * The words of the title of the release [name] which count, the ones in front of its season or episode. What a
     * release adds to a title doesn't count: tags ("1080p", "DUBBED", "WEB-DL", "German"), years, countries ("US",
     * "UK"), "and", anything in brackets and a site in front. Null for a name without a season or episode.
     */
    fun titleWordsOfRelease(name: String): List<String>? {
        val withoutSite = name.replace(sitePrefixPattern, "")
        val titleEnd = titleEndPattern.find(withoutSite) ?: return null
        return titleWordsOf(withoutSite.substring(0, titleEnd.range.first).replace(bracketPattern, " "))
    }

    /** True if the title of the release [name] ([titleWordsOfRelease]) is the series [title], no more and no less. */
    fun isOfSeries(name: String, title: String): Boolean {
        val titleWords = titleWordsOf(title)
        return titleWords.isNotEmpty() && titleWordsOfRelease(name) == titleWords
    }

    /**
     * The title of the release [name] if it starts with the series [title] and goes on, null otherwise. That is a
     * tagline ("Dobi A Nice Tagline 2022 S01E01") or a sister series with a longer title ("Dobi Fana S05E11"), which
     * has the same seasons and episodes: only the databases can tell, see `SeriesReleases`.
     */
    fun longerTitleOf(name: String, title: String): String? {
        val titleWords = titleWordsOf(title)
        val releaseWords = titleWordsOfRelease(name) ?: return null
        if (titleWords.isEmpty() || releaseWords.size <= titleWords.size || releaseWords.take(titleWords.size) != titleWords) return null
        return releaseWords.joinToString(" ")
    }

    /**
     * True if the release [name] names the [title]: its words one after the other as whole words, in front of the year
     * and the quality ([titlePartOf]; a site or a group may be in front, the original title behind). Written together counts too ("Dobi.Fana" and
     * "DobiFana"), a leading article of the title may be left out where the name starts. Not a name which only has the
     * words of the title inside other words or apart ("My Dobi Friends Secret Fanatic" isn't "Dobi Fana"), or has them
     * in the tags behind ("Kevu Pabi 2017 WEB-DL 2160p Dobi Scenes" isn't "Dobi"). What
     * [titleWordsOf] leaves out doesn't count, a title without other words is in any name.
     */
    fun namesTitle(name: String, title: String): Boolean {
        val releaseWords = titleWordsOf(titlePartOf(name.replace(sitePrefixPattern, ""), title))
        val titleWords = titleWordsOf(title)
        if (titleWords.isEmpty()) return true
        if (releaseWords.indices.any { startsWithTitle(releaseWords, it, titleWords) }) return true
        // without its article only where the name starts: "Kevus Fana" isn't "The Fana"
        val withoutArticle = titleWords.drop(1).takeIf { titleWords.size > 1 && titleWords.first() in articles } ?: return false
        return startsWithTitle(releaseWords, 0, withoutArticle)
    }

    /**
     * True if the movie release [name] is called exactly one of the [titles], or two of them one after the other (the
     * original title next to the other one). Stricter than [namesTitle]: "Dobi 2" and "My Dobi" aren't "Dobi". False for
     * a title without words which count ([titleWordsOf]), that can't be told.
     */
    fun isCalled(name: String, titles: List<String>): Boolean {
        val wanted = titles.map { titleWordsOf(it).joinToString("") }.filter { it.isNotEmpty() }.distinct()
        return titles.any { title ->
            val called = titleWordsOf(titlePartOf(name.replace(sitePrefixPattern, ""), title).replace(leadingBracketsPattern, "")).joinToString("")
            called in wanted || wanted.any { first -> wanted.any { second -> first != second && called == first + second } }
        }
    }

    // where the title of a movie ends: its year, the resolution or the source
    private val movieTitleEndPattern = ("(?i)(?<![\\p{L}\\p{N}])(?:(?:19|20)[0-9]{2}|[0-9]{3,4}[pi]|4k|uhd|web[ ._-]?(?:dl|rip)|blu-?ray|" +
            "bd-?rip|br-?rip|dvd-?rip|hdtv|remux|[xh][ .]?26[45]|hevc)(?![\\p{L}\\p{N}])").toRegex()

    // "[Group] [1080p] Title 2019", the tags there don't end the title
    private val leadingBracketsPattern = "^(?:\\s*(?:$bracketPattern))+".toRegex()

    /**
     * The release [name] up to its year or quality, whichever is first. Not one the [title] has itself ("Dobi 1999 II")
     * and none without a word in front ("2019 Dobi Fana 1080p"). The whole name if it has neither.
     */
    private fun titlePartOf(name: String, title: String): String {
        val start = leadingBracketsPattern.find(name)?.range?.last?.plus(1) ?: 0
        val inTitle = movieTitleEndPattern.findAll(title).map { it.value.lowercase() }.toSet()
        val end = movieTitleEndPattern.findAll(name, start)
            .firstOrNull { it.value.lowercase() !in inTitle && titleWordsOf(name.substring(start, it.range.first)).isNotEmpty() }
        return if (end == null) name else name.substring(0, end.range.first)
    }

    private val articles = setOf("the", "a", "an")

    /**
     * Whether the [releaseWords] from [start] on are the [titleWords], one by one or written together ("DobiFana" for
     * "Dobi Fana", "Dobi Fana" for "DobiFana").
     */
    private fun startsWithTitle(releaseWords: List<String>, start: Int, titleWords: List<String>): Boolean {
        if (releaseWords.subList(start, releaseWords.size).take(titleWords.size) == titleWords) return true
        val joined = titleWords.joinToString("")
        val run = StringBuilder()
        for (word in releaseWords.subList(start, releaseWords.size)) {
            run.append(word)
            if (run.length >= joined.length) break
        }
        return run.toString() == joined
    }

    private fun words(text: String): List<String> =
        ReleaseNames.removeSpecialCharacters(text.lowercase()).split(" ").filter { it.isNotEmpty() }

    /** On both sides, so a title which has a tag word ("Dobi HD") still matches its releases. */
    private fun titleWordsOf(text: String): List<String> =
        words(text).filter { !optionalTitleWordPattern.matches(it) && it !in tagWords }

    /** Single episodes, several seasons and releases which don't name a season are not accepted. */
    fun isSeason(name: String, season: Int): Boolean {
        if (rangePattern.containsMatchIn(name) || episodePattern.containsMatchIn(name)) return false
        val seasons = seasonPattern.findAll(name).map { it.groupValues[1].toInt() }.toSet()
        return seasons == setOf(season)
    }
}
