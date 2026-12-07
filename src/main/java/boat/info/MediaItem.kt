package boat.info

data class MediaItem(
    val title: String,
    var originalTitle: String? = null,
    val year: Int? = null,
    var type: MediaType? = null,
    var id: String? = null
) {
    /**
     * The other names a title is known under (the aliases TheTVDB returns), only used to match a search query. Null for
     * items of an older cache file, which were stored before the aliases were kept.
     */
    var aliases: List<String>? = null

    var seasonCount: Int? = null

    /** Like "tt0123456", as far as TheTVDB tells it. */
    var imdbId: String? = null

    override fun toString(): String {
        return StringBuilder().append("[$title]")
            .append(if (originalTitle != null) "[$originalTitle]" else "")
            .append(if (year != null) "[$year]" else "")
            .append(if (type != null) "[$type]" else "")
            .append(if (seasonCount != null) "[SC:$seasonCount]" else "")
            .append(if (id != null) "[ID:$id]" else "")
            .append("\n")
            .toString()
    }
}
