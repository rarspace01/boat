package boat.media

data class MediaItem(
    val title: String,
    var originalTitle: String? = null,
    val year: Int? = null,
    var type: MediaType? = null,
    var id: String? = null,
    /** Only this season of a series is wanted, null for the whole title. */
    val season: Int? = null,
    /** Only this episode of [season] is wanted, null for the whole season. */
    val episode: Int? = null,
    /**
     * Wanted again in a better quality: only releases of at least this height are taken (1080, or 720 which comes
     * before any better one), and the files the library has don't count as downloaded. Null for a title which is
     * wanted because it is missing.
     */
    val minimumHeight: Int? = null,
) {
    /**
     * The other names a title is known under (the aliases TheTVDB returns), only used to match a search query. Null for
     * items of an older cache file, which were stored before the aliases were kept.
     */
    var aliases: List<String>? = null

    var seasonCount: Int? = null

    /** Like "tt0123456", as far as TheTVDB tells it. */
    var imdbId: String? = null

    /** The language the title was made in, a two letter code, null if the database doesn't tell it or for an older cache entry. */
    var originalLanguage: String? = null

    /** The url of the poster (cover picture) at TMDB or TVDB, null if the search had none or for an older cache entry. */
    var posterUrl: String? = null

    /** How many users of TMDB rated a movie, null for a series, a title of TVDB or an older cache entry. */
    var voteCount: Int? = null

    /** The page of the title at TMDB or TVDB, by its id, e.g. "{tmdb-12}". Null for another or no id. */
    fun databaseUrl(): String? {
        val match = DATABASE_ID.find(id ?: return null) ?: return null
        val (provider, number) = match.destructured
        val isSeries = type == MediaType.Series
        return when (provider.lowercase()) {
            "tmdb" -> "https://www.themoviedb.org/${if (isSeries) "tv" else "movie"}/$number"
            else -> "https://thetvdb.com/dereferrer/${if (isSeries) "series" else "movie"}/$number"
        }
    }

    override fun toString(): String {
        return StringBuilder().append("[$title]")
            .append(if (originalTitle != null) "[$originalTitle]" else "")
            .append(if (year != null) "[$year]" else "")
            .append(if (type != null) "[$type]" else "")
            .append(if (season != null) "[S$season]" else "")
            .append(if (episode != null) "[E$episode]" else "")
            .append(if (minimumHeight != null) "[>=${minimumHeight}p]" else "")
            .append(if (seasonCount != null) "[SC:$seasonCount]" else "")
            .append(if (id != null) "[ID:$id]" else "")
            .append("\n")
            .toString()
    }

    private companion object {
        val DATABASE_ID = Regex("\\{(tmdb|tvdb)-(\\d+)}", RegexOption.IGNORE_CASE)
    }
}
