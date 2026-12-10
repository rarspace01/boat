package boat.info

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
) {
    /**
     * The other names a title is known under (the aliases TheTVDB returns), only used to match a search query. Null for
     * items of an older cache file, which were stored before the aliases were kept.
     */
    var aliases: List<String>? = null

    var seasonCount: Int? = null

    /** Like "tt0123456", as far as TheTVDB tells it. */
    var imdbId: String? = null

    /** The url of the poster (cover picture) at TMDB or TVDB, null if the search had none or for an older cache entry. */
    var posterUrl: String? = null

    override fun toString(): String {
        return StringBuilder().append("[$title]")
            .append(if (originalTitle != null) "[$originalTitle]" else "")
            .append(if (year != null) "[$year]" else "")
            .append(if (type != null) "[$type]" else "")
            .append(if (season != null) "[S$season]" else "")
            .append(if (episode != null) "[E$episode]" else "")
            .append(if (seasonCount != null) "[SC:$seasonCount]" else "")
            .append(if (id != null) "[ID:$id]" else "")
            .append("\n")
            .toString()
    }
}
