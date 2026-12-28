package boat.media

import boat.core.BoatSettings
import boat.core.Formatting.urlEncode
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.text.ParseException
import java.text.SimpleDateFormat
import java.time.Duration
import java.util.Calendar
import java.util.Locale
import java.util.function.Consumer

@Service
class TheMovieDataBaseService @Autowired constructor(private val httpHelper: HttpHelper, private val settings: BoatSettings = BoatSettings()) {
    private val apiRootUrl = "https://api.themoviedb.org/3"
    private val apiKey: String get() = settings.tmdbApiKey.orEmpty()
    private val baseUrl: String get() = String.format("%s/search/multi?api_key=%s", apiRootUrl, apiKey)
    private val logger by LoggerDelegate()

    /**
     * TMDB allows about 50 requests per second. All requests of boat share this limit, a request over it waits for its
     * turn. One every 25 ms instead of 40 at once at the start of every second, which could be 80 within a moment.
     */
    internal var rateLimiter: RateLimiter = RateLimiter.of(
        "tmdb",
        RateLimiterConfig.custom()
            .limitForPeriod(1)
            .limitRefreshPeriod(Duration.ofSeconds(1).dividedBy(REQUESTS_PER_SECOND.toLong()))
            .timeoutDuration(MAX_WAIT_FOR_TURN)
            .build()
    )

    internal var pause: (Duration) -> Unit = { Thread.sleep(it.toMillis()) }

    /** An empty page if there is none. A request TMDB refuses for being one too many is tried once more. */
    private fun getPage(url: String): String {
        val response = request(url) ?: return ""
        if (response.status != TOO_MANY_REQUESTS) return response.page
        val wait = Duration.ofSeconds((response.retryAfterSeconds ?: 1).coerceIn(1, MAX_RETRY_AFTER_SECONDS))
        logger.warn("TMDB refused a request as one too many, trying again in {}s", wait.toSeconds())
        pause(wait)
        return request(url)?.page ?: ""
    }

    private fun request(url: String): HttpHelper.PageResponse? {
        if (!rateLimiter.acquirePermission()) {
            logger.warn("gave up waiting for the turn of a TMDB request")
            return null
        }
        return httpHelper.getPageResponse(url)
    }

    fun search(name: String?): List<MediaItem>? {
        if (name == null) return emptyList()
        return parseResponsePage(getPage("$baseUrl&query=${urlEncode(name)}"))
    }

    fun search(name: String?, year: Int): List<MediaItem>? {
        val urlString = String.format("%s&query=%s&year=%d", baseUrl, urlEncode(name!!), year)
        val page = getPage(urlString)
        return parseResponsePage(page)
    }

    /**
     * Searches only movies or only series. Unlike search/multi, which ignores the year, these endpoints filter by it.
     */
    fun search(name: String, year: Int, mediaType: MediaType): List<MediaItem>? {
        val (path, yearParameter) = if (mediaType == MediaType.Series) "tv" to "first_air_date_year" else "movie" to "year"
        val page = getPage("$apiRootUrl/search/$path?api_key=$apiKey&query=${urlEncode(name)}&$yearParameter=$year")
        return parseResponsePage(page, path)
    }

    /**
     * The media items of a search response. Null if there was no usable answer (no response, no JSON or an error
     * like an invalid api key), which is something else than an answer without results.
     */
    fun parseResponsePage(pageContent: String?, defaultMediaType: String? = null): List<MediaItem>? {
        if (pageContent.isNullOrBlank()) {
            return null
        }
        val mediaItems: MutableList<MediaItem> = ArrayList()
        val jsonRoot = try {
            JsonParser.parseString(pageContent)
        } catch (_: JsonParseException) {
            return null
        }
        if (!jsonRoot.isJsonObject) return null
        val results = jsonRoot.asJsonObject["results"]
        if (results == null || !results.isJsonArray) return null
        val jsonArray = results.asJsonArray
        jsonArray.forEach(Consumer { jsonMedia: JsonElement ->
            val jsonMediaObject = jsonMedia.asJsonObject
            // typed searches (search/movie, search/tv) don't return a media_type
            val mediaTypeString = (jsonMediaObject["media_type"]?.asString ?: defaultMediaType)?.lowercase(Locale.getDefault())
            mediaTypeString?.let { parseMediaObject(jsonMediaObject, it) }?.let { mediaItems.add(it) }
        })
        return mediaItems
    }

    fun findById(id: String, mediaType: MediaType): MediaItem? {
        val path = if (mediaType == MediaType.Series) "tv" else "movie"
        val page = getPage("$apiRootUrl/$path/${urlEncode(id)}?api_key=$apiKey")
        return parseDetailsPage(page, mediaType)
    }

    /** The TVDB id of a series, null if TMDB doesn't know it or doesn't answer. */
    fun tvdbIdOfSeries(id: String): String? =
        parseTvdbId(getPage("$apiRootUrl/tv/${urlEncode(id)}/external_ids?api_key=$apiKey"))

    fun parseTvdbId(pageContent: String?): String? {
        if (pageContent.isNullOrBlank()) return null
        return try {
            JsonParser.parseString(pageContent).asJsonObject["tvdb_id"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 }?.toString()
        } catch (_: Exception) {
            null
        }
    }

    /** The IMDb id (like "tt0123456") of a series, null if TMDB doesn't know it or doesn't answer. */
    fun imdbId(id: String): String? =
        parseImdbId(getPage("$apiRootUrl/tv/${urlEncode(id)}/external_ids?api_key=$apiKey"))

    fun parseImdbId(pageContent: String?): String? {
        if (pageContent.isNullOrBlank()) return null
        return runCatching { JsonParser.parseString(pageContent).asJsonObject["imdb_id"]?.takeIf { !it.isJsonNull }?.asString }
            .getOrNull()?.takeIf { it.startsWith("tt") }
    }

    /** The names of the seasons of a series by their number (no specials), empty if TMDB doesn't know them. */
    fun seasonNames(id: String): Map<Int, String> =
        parseSeasonNames(getPage("$apiRootUrl/tv/${urlEncode(id)}?api_key=$apiKey"))

    fun parseSeasonNames(pageContent: String?): Map<Int, String> {
        if (pageContent.isNullOrBlank()) return emptyMap()
        return try {
            JsonParser.parseString(pageContent).asJsonObject["seasons"]?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
                val season = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val number = season["season_number"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 } ?: return@mapNotNull null
                val name = season["name"]?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                number to name
            }.orEmpty().toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** The other titles a series is known under (other countries, other spellings), empty if TMDB doesn't know any. */
    fun seriesAlternativeTitles(id: String): List<String> =
        parseAlternativeTitles(getPage("$apiRootUrl/tv/${urlEncode(id)}/alternative_titles?api_key=$apiKey"))

    fun parseAlternativeTitles(pageContent: String?): List<String> {
        if (pageContent.isNullOrBlank()) return emptyList()
        return try {
            JsonParser.parseString(pageContent).asJsonObject["results"]?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
                element.takeIf { it.isJsonObject }?.asJsonObject?.get("title")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
            }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * The years of the premiere and the theatrical releases (all countries) of a movie, ascending. TMDB's own release
     * date of a movie is the first theatrical release it knows, which can be a year after the premiere IMDb names.
     */
    fun movieTheatricalYears(id: String): List<Int> =
        parseTheatricalYears(getPage("$apiRootUrl/movie/${urlEncode(id)}/release_dates?api_key=$apiKey"))

    fun parseTheatricalYears(pageContent: String?): List<Int> {
        if (pageContent.isNullOrBlank()) return emptyList()
        return try {
            JsonParser.parseString(pageContent).asJsonObject["results"].asJsonArray.flatMap { country ->
                country.asJsonObject["release_dates"].asJsonArray.mapNotNull { release ->
                    val releaseObject = release.asJsonObject
                    // 1 premiere, 2 limited theatrical, 3 theatrical; the rest are digital, physical and TV releases
                    val type = releaseObject["type"]?.takeIf { !it.isJsonNull }?.asInt
                    val date = releaseObject["release_date"]?.takeIf { !it.isJsonNull }?.asString
                    if (type in 1..3) date?.take(4)?.toIntOrNull() else null
                }
            }.distinct().sorted()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** The runtime of a movie in minutes, null if TMDB doesn't know it. */
    fun movieRuntime(id: String): Int? =
        parseRuntime(getPage("$apiRootUrl/movie/${urlEncode(id)}?api_key=$apiKey"))

    fun parseRuntime(pageContent: String?): Int? {
        if (pageContent.isNullOrBlank()) return null
        return try {
            JsonParser.parseString(pageContent).asJsonObject["runtime"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 }
        } catch (_: Exception) {
            null
        }
    }

    /** The runtimes in minutes by episode number of a season of a series, empty if TMDB doesn't know them. */
    fun episodeRuntimes(id: String, season: Int): Map<Int, Int> =
        parseEpisodeRuntimes(getPage("$apiRootUrl/tv/${urlEncode(id)}/season/$season?api_key=$apiKey"))

    fun parseEpisodeRuntimes(pageContent: String?): Map<Int, Int> {
        if (pageContent.isNullOrBlank()) return emptyMap()
        return try {
            JsonParser.parseString(pageContent).asJsonObject["episodes"].asJsonArray.mapNotNull { element ->
                val episode = element.asJsonObject
                val number = episode["episode_number"]?.takeIf { !it.isJsonNull }?.asInt ?: return@mapNotNull null
                val runtime = episode["runtime"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 } ?: return@mapNotNull null
                number to runtime
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** The episode numbers of a season of a series, also those without a runtime, empty if TMDB doesn't know them. */
    fun episodeNumbers(id: String, season: Int): Set<Int> =
        parseEpisodeNumbers(getPage("$apiRootUrl/tv/${urlEncode(id)}/season/$season?api_key=$apiKey"))

    fun parseEpisodeNumbers(pageContent: String?): Set<Int> {
        if (pageContent.isNullOrBlank()) return emptySet()
        return try {
            JsonParser.parseString(pageContent).asJsonObject["episodes"].asJsonArray
                .mapNotNull { it.asJsonObject["episode_number"]?.takeIf { number -> !number.isJsonNull }?.asInt }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    /** The TMDB id of the series with the TVDB id [tvdbId], null if TMDB doesn't know it or doesn't answer. */
    fun tmdbIdOfTvdbSeries(tvdbId: String): String? =
        parseFoundSeriesId(getPage("$apiRootUrl/find/${urlEncode(tvdbId)}?external_source=tvdb_id&api_key=$apiKey"))

    fun parseFoundSeriesId(pageContent: String?): String? {
        if (pageContent.isNullOrBlank()) return null
        return runCatching {
            JsonParser.parseString(pageContent).asJsonObject["tv_results"].asJsonArray.firstOrNull()?.asJsonObject?.get("id")?.asInt?.toString()
        }.getOrNull()
    }

    /** The German titles of a movie or series, the one of TMDB first, then the others of the German speaking countries. */
    fun germanTitles(id: String, mediaType: MediaType): List<String> {
        val path = if (mediaType == MediaType.Series) "tv" else "movie"
        return parseGermanTitles(getPage("$apiRootUrl/$path/${urlEncode(id)}?language=de-DE&append_to_response=alternative_titles&api_key=$apiKey"))
    }

    fun parseGermanTitles(pageContent: String?): List<String> {
        if (pageContent.isNullOrBlank()) return emptyList()
        fun JsonObject.text(field: String) = this[field]?.takeIf { it.isJsonPrimitive }?.asString
        return try {
            val details = JsonParser.parseString(pageContent).asJsonObject
            // a movie has them as "titles", a series as "results"
            val others = details["alternative_titles"]?.takeIf { it.isJsonObject }?.asJsonObject?.let { it["titles"] ?: it["results"] }
                ?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { it.takeIf { title -> title.isJsonObject }?.asJsonObject }.orEmpty()
                .filter { it.text("iso_3166_1") in GERMAN_SPEAKING_COUNTRIES }.map { it.text("title") }
            (listOf(details.text("title") ?: details.text("name")) + others).filterNotNull().filter { it.isNotBlank() }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun parseDetailsPage(pageContent: String?, mediaType: MediaType): MediaItem? {
        if (pageContent.isNullOrBlank()) return null
        return try {
            val jsonRoot = JsonParser.parseString(pageContent)
            if (!jsonRoot.isJsonObject) return null
            val jsonMediaObject = jsonRoot.asJsonObject
            if (!jsonMediaObject.has("id")) return null
            parseMediaObject(jsonMediaObject, if (mediaType == MediaType.Series) "tv" else "movie")
        } catch (_: Exception) {
            null
        }
    }

    private fun parseMediaObject(jsonMediaObject: JsonObject, mediaTypeString: String): MediaItem? {
        var title: String? = null
        var originalTitle: String? = null
        if (mediaTypeString.contains("tv")) {
            title = jsonMediaObject["name"].asString
            originalTitle = jsonMediaObject["original_name"].asString
        } else {
            val titleElement = jsonMediaObject["title"]
            val originalTitleElement = jsonMediaObject["original_title"]
            if (titleElement != null) {
                title = titleElement.asString
            }
            if (originalTitleElement != null) {
                originalTitle = originalTitleElement.asString
            }
        }
        val mediaType = determineMediaType(mediaTypeString)
        var year: Int? = null
        var seasonCount: Int? = null
        try {
            val calendar = Calendar.getInstance()
            val releaseDate = jsonMediaObject["release_date"]
            val firstAirDate = jsonMediaObject["first_air_date"]
            val releaseDateString = if (releaseDate != null) releaseDate.asString else firstAirDate?.asString
            if (releaseDateString != null) {
                calendar.time = SimpleDateFormat("yyyy-MM-dd").parse(releaseDateString)
                year = calendar[Calendar.YEAR]
            }
        } catch (_: ParseException) {
        }

        // TMDB search multi doesn't provide season_count usually, 
        // but sometimes it's available in other contexts.
        // If it's a TV show, we might want it.
        if (jsonMediaObject.has("season_count")) {
            seasonCount = jsonMediaObject["season_count"].asInt
        } else if (jsonMediaObject.has("number_of_seasons")) {
            // provided by the tv details endpoint
            seasonCount = jsonMediaObject["number_of_seasons"].asInt
        }

        if (title != null || originalTitle != null) {
            val mediaItem = MediaItem(title ?: originalTitle!!, originalTitle, year, mediaType)
            mediaItem.seasonCount = seasonCount
            mediaItem.originalLanguage = OriginalLanguage.code(jsonMediaObject["original_language"]?.takeIf { !it.isJsonNull }?.asString)
            mediaItem.posterUrl = jsonMediaObject["poster_path"]?.takeIf { !it.isJsonNull }?.asString
                ?.takeIf { it.startsWith("/") }?.let { "$POSTER_URL_PREFIX$it" }
            // only for movies: most series come from TVDB, which has no such number to compare it with
            if (mediaType == MediaType.Movie) {
                mediaItem.voteCount = jsonMediaObject["vote_count"]?.takeIf { !it.isJsonNull }?.asInt
            }
            if (jsonMediaObject.has("id")) {
                mediaItem.id = "{tmdb-${jsonMediaObject["id"].asInt}}"
            }
            return mediaItem
        }
        return null
    }

    private fun determineMediaType(mediaTypeString: String): MediaType {
        val mediaTypeStringCleaned = mediaTypeString.lowercase(Locale.getDefault())
        return if (mediaTypeStringCleaned.contains("movie")) {
            MediaType.Movie
        } else if (mediaTypeStringCleaned.contains("series") || mediaTypeStringCleaned.contains("tv")) {
            MediaType.Series
        } else {
            MediaType.Other
        }
    }


    companion object {
        private val GERMAN_SPEAKING_COUNTRIES = setOf("DE", "AT", "CH")

        const val REQUESTS_PER_SECOND = 40
        private val MAX_WAIT_FOR_TURN: Duration = Duration.ofMinutes(2)
        private const val TOO_MANY_REQUESTS = 429
        private const val MAX_RETRY_AFTER_SECONDS = 10L
        /** A small size of the posters, enough for the few results of a search which show them. */
        const val POSTER_URL_PREFIX = "https://image.tmdb.org/t/p/w185"
    }
}
