package boat.media

/**
 * The key of a lookup in the [MediaCache]. [text] is how the cache file stores it, so the format must not change:
 * older files are read with [parse].
 */
sealed class MediaCacheKey(val text: String) {
    /** TMDB and TVDB searched for [name]. */
    class Search(val name: String) : MediaCacheKey("$SEARCH_PREFIX$name")

    /** TMDB and TVDB searched for [name] of [year]. */
    class SearchWithYear(val name: String, val year: Int) : MediaCacheKey("$SEARCH_PREFIX$name:$year")

    /** A search for [name] of a [type], null for both. */
    class SearchWithType(val name: String, val type: MediaType?) : MediaCacheKey("$SEARCH_PREFIX$name:$type")

    /** The typed TMDB search of [name] filtered by [year], kept apart from the other searches. */
    class YearSearch(val name: String, val year: Int, val type: MediaType?) : MediaCacheKey("yearSearch:$name:$year:$type")

    /** A title by its remote media id, e.g. `{tmdb-27205}`. */
    class RemoteId(val remoteMediaId: String) : MediaCacheKey("$REMOTE_ID_PREFIX$remoteMediaId")

    /** The original language of the title [remoteMediaId]. Apart from [RemoteId]: a movie and a series can have the same TMDB id. */
    class OriginalLanguage(val remoteMediaId: String, val type: MediaType) : MediaCacheKey("$LANGUAGE_PREFIX$type:$remoteMediaId")

    override fun toString(): String = text

    override fun equals(other: Any?): Boolean = other is MediaCacheKey && other.text == text

    override fun hashCode(): Int = text.hashCode()

    companion object {
        private const val SEARCH_PREFIX = "search:"
        private const val REMOTE_ID_PREFIX = "id:"
        private const val LANGUAGE_PREFIX = "language:"
        private val YEAR_SEARCH = "^yearSearch:(.+):(\\d+):(\\w+)$".toRegex()
        private val SEARCH_WITH_YEAR = "^search:(.+):(\\d+)$".toRegex()
        private val SEARCH_WITH_TYPE = "^search:(.+):(\\w+)$".toRegex()

        /** The key of a [text] of the cache file, null for one this version doesn't know. */
        fun parse(text: String): MediaCacheKey? {
            YEAR_SEARCH.matchEntire(text)?.let { match ->
                val (name, year, type) = match.destructured
                return if (isMediaType(type)) YearSearch(name, year.toInt(), mediaTypeOf(type)) else null
            }
            if (text.startsWith(REMOTE_ID_PREFIX)) return RemoteId(text.removePrefix(REMOTE_ID_PREFIX))
            if (text.startsWith(LANGUAGE_PREFIX)) {
                val (type, id) = text.removePrefix(LANGUAGE_PREFIX).split(':', limit = 2).takeIf { it.size == 2 } ?: return null
                return mediaTypeOf(type)?.let { OriginalLanguage(id, it) }
            }
            if (!text.startsWith(SEARCH_PREFIX)) return null
            SEARCH_WITH_YEAR.matchEntire(text)?.let { match ->
                val (name, year) = match.destructured
                return SearchWithYear(name, year.toInt())
            }
            SEARCH_WITH_TYPE.matchEntire(text)?.let { match ->
                val (name, type) = match.destructured
                if (isMediaType(type)) return SearchWithType(name, mediaTypeOf(type))
            }
            return Search(text.removePrefix(SEARCH_PREFIX))
        }

        // the keys hold the media type as its name or "null"
        private fun isMediaType(type: String) = type == "null" || mediaTypeOf(type) != null

        private fun mediaTypeOf(type: String) = MediaType.entries.firstOrNull { it.name == type }
    }
}
