package boat.subtitles

import boat.core.BoatSettings
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant

/**
 * A subtitle OpenSubtitles or another [SubtitleProvider] has for a video. [hashMatch] if it was uploaded with the hash
 * of this very file.
 */
data class SubtitleMatch(
    val language: String,
    val release: String?,
    /** with the sounds written out ("[door creaks]") */
    val hearingImpaired: Boolean,
    /** forced: only where the speech is in another language */
    val foreignPartsOnly: Boolean,
    val downloadCount: Int,
    val hashMatch: Boolean,
    /** what the download of step 2 asks for */
    val fileId: Long?,
    /** what OpenSubtitles takes the video for, e.g. "Show S01E02" */
    val feature: String?,
    /** the [SubtitleProvider.name] which found it, null for OpenSubtitles (and in the lookups of before there were others) */
    val provider: String? = null,
    /** where the file of a [provider] is fetched from, it has no download step */
    val url: String? = null,
) {
    /** Whether it can be downloaded: OpenSubtitles needs the [fileId], another provider the [url]. */
    val downloadable: Boolean get() = if (provider == null) fileId != null else url != null
}

/** What a video is to OpenSubtitles, for the search by id when its hash isn't known there. */
sealed interface SubtitleQuery {
    /** A movie by its TMDB id. */
    data class Movie(val tmdbId: Long) : SubtitleQuery

    /** An episode of the series with the IMDb id [imdbId] ("tt0123456" or the number). */
    data class EpisodeByImdb(val imdbId: String, val season: Int, val episode: Int) : SubtitleQuery

    /** An episode of the series with the TMDB id [tmdbId]. */
    data class EpisodeByTmdb(val tmdbId: Long, val season: Int, val episode: Int) : SubtitleQuery

    /**
     * An episode of the series with the TVDB id [tvdbId] (Subvault knows it), [imdbId] the IMDb id TheTVDB tells for it
     * (OpenSubtitles knows no TVDB ids), null if it tells none.
     */
    data class EpisodeByTvdb(val tvdbId: Long, val season: Int, val episode: Int, val imdbId: String?) : SubtitleQuery
}

/** What a search gave. */
sealed interface SubtitleSearch {
    /** [complete] false if OpenSubtitles had more than one page (50) of subtitles: the others are missing. */
    data class Found(val matches: List<SubtitleMatch>, val complete: Boolean = true) : SubtitleSearch

    /** Too many requests (429), also after trying again: OpenSubtitles wants a longer break. */
    data class RateLimited(val retryAfterSeconds: Long?) : SubtitleSearch

    /** The api key was refused (401, 403): no other search can work either. */
    data class Refused(val status: Int) : SubtitleSearch

    /** No answer, or one which can't be read: says nothing about the video. */
    data class Failed(val reason: String) : SubtitleSearch
}

/** The session of the user, for the downloads: valid for a day, [apiHost] the host this user is to ask. */
data class OpenSubtitlesLogin(val token: String, val apiHost: String, val loggedInAt: Instant, val allowedDownloads: Int?, val vip: Boolean)

/** What logging in gave. */
sealed interface LoginResult {
    data class LoggedIn(val login: OpenSubtitlesLogin) : LoginResult

    /** No user or password set, or OpenSubtitles refused them (401, 403). */
    data class Refused(val reason: String) : LoginResult

    data class Failed(val reason: String) : LoginResult
}

/** What asking for the download of a subtitle gave. */
sealed interface DownloadLink {
    /** [remaining] downloads are left today, the count starts again at [resetAt]. */
    data class Link(val url: String, val fileName: String?, val remaining: Int?, val resetAt: Instant?) : DownloadLink

    /** The downloads of today are used up (406). */
    data object LimitReached : DownloadLink

    /** The session isn't valid anymore (401): log in again. */
    data object LoggedOut : DownloadLink

    /** The subtitle isn't there anymore (404, 410). */
    data class Gone(val status: Int) : DownloadLink

    data class Failed(val reason: String) : DownloadLink
}

/** How [OpenSubtitles] talks to the api, a fake in the tests. */
internal interface OpenSubtitlesTransport {
    fun get(url: String, headers: Map<String, String>): HttpHelper.PageResponse
    fun post(url: String, body: String, headers: Map<String, String>): HttpHelper.PageResponse
    /** The bytes of [url], null without an answer. */
    fun bytes(url: String): HttpHelper.BinaryResponse?
}

/**
 * The search of the OpenSubtitles.com REST api by the hash of a video ([OpenSubtitlesHash]). A search doesn't count
 * against the daily download limit of the account, only the api key (`OPENSUBTITLES_APIKEY`) is needed for it. The
 * downloads log in as the user (`OPENSUBTITLES_USER`, `OPENSUBTITLES_PASSWORD`), whose account has the daily limit (VIP:
 * 1000), and ask the host the login names (VIP users have their own).
 *
 * OpenSubtitles allows 5 requests a second from an address and answers more with 429. Every request of boat takes its
 * turn at [rateLimiter] (one instance, so the lookup and any other caller share it), and one refused that way is tried
 * again after the pause OpenSubtitles asks for.
 */
@Component
class OpenSubtitles internal constructor(
    private val apiKey: () -> String?,
    private val transport: OpenSubtitlesTransport,
    private val rateLimiter: RateLimiter = defaultRateLimiter(),
    private val pause: (Duration) -> Unit = { Thread.sleep(it) },
    private val credentials: () -> Pair<String, String>? = { null },
    private val clock: () -> Instant = Instant::now,
) {
    @Autowired
    constructor(settings: BoatSettings, httpHelper: HttpHelper) : this(
        { settings.openSubtitlesApiKey },
        object : OpenSubtitlesTransport {
            override fun get(url: String, headers: Map<String, String>) = httpHelper.getPageResponse(url, headers)
            override fun post(url: String, body: String, headers: Map<String, String>) = httpHelper.postPageResponse(url, body, headers)
            override fun bytes(url: String) = runCatching { httpHelper.getBinary(url, headers = mapOf("User-Agent" to USER_AGENT)) }.getOrNull()
        },
        credentials = { settings.openSubtitlesUser?.let { user -> settings.openSubtitlesPassword?.let { user to it } } },
    )

    val isConfigured: Boolean get() = apiKey() != null

    /** Whether subtitles can be downloaded: an api key, a user and a password. */
    val canDownload: Boolean get() = isConfigured && credentials() != null

    private fun headers(key: String, token: String? = null) = buildMap {
        put("Api-Key", key)
        put("User-Agent", USER_AGENT)
        put("Accept", "application/json")
        token?.let { put("Authorization", "Bearer $it") }
    }

    /** Logs the user in, the session is valid for a day. Not more often than needed: OpenSubtitles limits logins. */
    fun login(): LoginResult {
        val key = apiKey() ?: return LoginResult.Refused("OPENSUBTITLES_APIKEY is not set")
        val (user, password) = credentials() ?: return LoginResult.Refused("OPENSUBTITLES_USER and OPENSUBTITLES_PASSWORD are not set")
        val body = JsonObject().apply { addProperty("username", user); addProperty("password", password) }.toString()
        val response = send { transport.post("$API_URL/login", body, headers(key) + ("Content-Type" to "application/json")) }
            ?: return LoginResult.Failed("gave up waiting for the turn of a request to OpenSubtitles")
        return when (response.status) {
            in 200..299 -> parseLogin(response.page, clock())?.let { LoginResult.LoggedIn(it) }
                ?: LoginResult.Failed("the answer of OpenSubtitles to the login can't be read")
            401, 403 -> LoginResult.Refused("OpenSubtitles refused the login (HTTP ${response.status}), check OPENSUBTITLES_USER and OPENSUBTITLES_PASSWORD")
            0 -> LoginResult.Failed("no answer from OpenSubtitles")
            else -> LoginResult.Failed("OpenSubtitles answered the login with HTTP ${response.status}")
        }
    }

    /** Asks for the download of the subtitle file [fileId], which counts against the daily limit of the user. */
    fun downloadLink(fileId: Long, login: OpenSubtitlesLogin): DownloadLink {
        val key = apiKey() ?: return DownloadLink.Failed("OPENSUBTITLES_APIKEY is not set")
        val body = JsonObject().apply { addProperty("file_id", fileId) }.toString()
        val response = send { transport.post("https://${login.apiHost}/api/v1/download", body, headers(key, login.token) + ("Content-Type" to "application/json")) }
            ?: return DownloadLink.Failed("gave up waiting for the turn of a request to OpenSubtitles")
        return when (response.status) {
            in 200..299 -> parseLink(response.page) ?: DownloadLink.Failed("the answer of OpenSubtitles to the download can't be read")
            401 -> DownloadLink.LoggedOut
            404, 410 -> DownloadLink.Gone(response.status)
            406 -> DownloadLink.LimitReached
            0 -> DownloadLink.Failed("no answer from OpenSubtitles")
            else -> DownloadLink.Failed("OpenSubtitles answered the download with HTTP ${response.status}")
        }
    }

    /** The subtitle file of a [DownloadLink.Link], null if it can't be fetched. */
    fun fetchFile(link: DownloadLink.Link): ByteArray? {
        if (!isOpenSubtitlesUrl(link.url)) return null
        if (!rateLimiter.acquirePermission()) return null
        return transport.bytes(link.url)?.takeIf { it.status == 200 && it.body.isNotEmpty() }?.body
    }

    /** The subtitles in [languages] (two letter codes) uploaded with the hash [hash], the others are left out. */
    fun searchByHash(hash: String, languages: Collection<String>): SubtitleSearch {
        val key = apiKey() ?: return SubtitleSearch.Refused(0)
        return search(key, searchUrl(hash, languages)) { matches -> matches.filter { it.hashMatch } }
    }

    /**
     * The subtitles in [languages] of the movie or episode [query], of any release: they were timed on another file,
     * which may differ (another cut, another frame rate), see [SubtitleSync].
     */
    fun searchById(query: SubtitleQuery, languages: Collection<String>): SubtitleSearch {
        val key = apiKey() ?: return SubtitleSearch.Refused(0)
        val url = idSearchUrl(query, languages) ?: return SubtitleSearch.Found(emptyList())
        return search(key, url) { it }
    }

    /**
     * The subtitles of [hash] and of the movie or episode [query] in [languages], with one request: the hash matches
     * ([SubtitleMatch.hashMatch]) first, then the others of [query]. OpenSubtitles answers with one page of 50, a
     * movie with more subtitles than that may miss hash matches: see [SubtitleSearch.Found.complete].
     */
    fun searchByHashAndId(hash: String, query: SubtitleQuery, languages: Collection<String>): SubtitleSearch {
        val key = apiKey() ?: return SubtitleSearch.Refused(0)
        val url = idSearchUrl(query, languages, hash) ?: return searchByHash(hash, languages)
        return search(key, url) { it }
    }

    private fun search(key: String, url: String, keep: (List<SubtitleMatch>) -> List<SubtitleMatch>): SubtitleSearch {
        val response = send { transport.get(url, headers(key)) }
            ?: return SubtitleSearch.Failed("gave up waiting for the turn of a request to OpenSubtitles")
        return when (response.status) {
            in 200..299 -> parse(response.page)?.let { matches -> SubtitleSearch.Found(keep(matches), isComplete(response.page, matches.size)) }
                ?: SubtitleSearch.Failed("the answer of OpenSubtitles can't be read")
            429 -> SubtitleSearch.RateLimited(response.retryAfterSeconds)
            401, 403 -> SubtitleSearch.Refused(response.status)
            0 -> SubtitleSearch.Failed("no answer from OpenSubtitles")
            else -> SubtitleSearch.Failed("OpenSubtitles answered with HTTP ${response.status}")
        }
    }

    /**
     * The answer, after waiting for the turn of the request. One refused as one too many (429) is tried [MAX_RETRIES]
     * times more, after the pause OpenSubtitles asks for. Null if the turn didn't come.
     */
    private fun send(request: () -> HttpHelper.PageResponse): HttpHelper.PageResponse? {
        var retries = 0
        while (true) {
            if (!rateLimiter.acquirePermission()) return null
            val response = request()
            if (response.status != TOO_MANY_REQUESTS || retries >= MAX_RETRIES) return response
            retries++
            // 10, 20, 30 seconds unless OpenSubtitles says how long
            val wait = Duration.ofSeconds((response.retryAfterSeconds ?: (10L * retries)).coerceIn(1, MAX_RETRY_WAIT_SECONDS))
            logger.info("OpenSubtitles asked to slow down, trying again in {}s", wait.toSeconds())
            pause(wait)
        }
    }

    companion object {
        private val logger by LoggerDelegate()

        /** Below the 5 a second OpenSubtitles allows from an address, which other clients there count against as well. */
        internal const val REQUESTS_PER_SECOND = 4L
        private val MAX_WAIT_FOR_TURN: Duration = Duration.ofMinutes(1)
        private const val TOO_MANY_REQUESTS = 429
        internal const val MAX_RETRIES = 3
        private const val MAX_RETRY_WAIT_SECONDS = 120L

        internal fun defaultRateLimiter(): RateLimiter = RateLimiter.of(
            "opensubtitles",
            RateLimiterConfig.custom()
                .limitForPeriod(1)
                .limitRefreshPeriod(Duration.ofSeconds(1).dividedBy(REQUESTS_PER_SECOND))
                .timeoutDuration(MAX_WAIT_FOR_TURN)
                .build()
        )

        const val DEFAULT_API_HOST = "api.opensubtitles.com"
        const val API_URL = "https://$DEFAULT_API_HOST/api/v1"

        /** OpenSubtitles asks every app to name itself. */
        const val USER_AGENT = "boat v1"

        /**
         * OpenSubtitles redirects a search whose parameters aren't sorted and in lower case, which costs a request:
         * they are written sorted.
         */
        internal fun searchUrl(hash: String, languages: Collection<String>): String {
            val parameters = sortedMapOf(
                "languages" to languages.map { it.lowercase() }.distinct().sorted().joinToString(","),
                "moviehash" to hash.lowercase(),
                "moviehash_match" to "only",
            )
            return "$API_URL/subtitles?" + parameters.entries.joinToString("&") { (name, value) -> name + "=" + encode(value) }
        }

        /**
         * The search by id, sorted like [searchUrl], with the [hash] of the video too if given (without
         * `moviehash_match`: the hash matches come first, then the other subtitles of [query]). Null for an IMDb id
         * which isn't one.
         */
        internal fun idSearchUrl(query: SubtitleQuery, languages: Collection<String>, hash: String? = null): String? {
            val parameters = sortedMapOf("languages" to languages.map { it.lowercase() }.distinct().sorted().joinToString(","))
            hash?.let { parameters["moviehash"] = it.lowercase() }
            when (query) {
                is SubtitleQuery.Movie -> parameters["tmdb_id"] = query.tmdbId.toString()
                is SubtitleQuery.EpisodeByImdb -> {
                    parameters["parent_imdb_id"] = imdbNumber(query.imdbId) ?: return null
                    parameters["season_number"] = query.season.toString()
                    parameters["episode_number"] = query.episode.toString()
                }
                is SubtitleQuery.EpisodeByTvdb -> {
                    parameters["parent_imdb_id"] = query.imdbId?.let(::imdbNumber) ?: return null
                    parameters["season_number"] = query.season.toString()
                    parameters["episode_number"] = query.episode.toString()
                }
                is SubtitleQuery.EpisodeByTmdb -> {
                    parameters["parent_tmdb_id"] = query.tmdbId.toString()
                    parameters["season_number"] = query.season.toString()
                    parameters["episode_number"] = query.episode.toString()
                }
            }
            return "$API_URL/subtitles?" + parameters.entries.joinToString("&") { (name, value) -> name + "=" + encode(value) }
        }

        /** The number of an IMDb id without "tt" and leading zeros, null if it isn't one. */
        private fun imdbNumber(imdbId: String) = imdbId.removePrefix("tt").trimStart('0').takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

        private fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("%2C", ",")

        /**
         * Only a host of OpenSubtitles gets the session of the user: the login names the host to ask, a VIP user gets
         * `vip-api.opensubtitles.com`.
         */
        internal fun isOpenSubtitlesHost(host: String): Boolean =
            host.equals("opensubtitles.com", ignoreCase = true) || host.lowercase().endsWith(".opensubtitles.com")

        internal fun isOpenSubtitlesUrl(url: String): Boolean =
            runCatching { java.net.URI(url) }.getOrNull()?.takeIf { it.scheme == "https" }?.host?.let(::isOpenSubtitlesHost) == true

        /** The answer of `/login`, null if it isn't one. */
        internal fun parseLogin(json: String, now: Instant): OpenSubtitlesLogin? {
            val root = runCatching { JsonParser.parseString(json) }.getOrNull()?.obj() ?: return null
            val token = root.text("token") ?: return null
            val host = root.text("base_url")?.removePrefix("https://")?.trimEnd('/')?.takeIf(::isOpenSubtitlesHost) ?: DEFAULT_API_HOST
            val user = root["user"]?.obj()
            return OpenSubtitlesLogin(token, host, now, user?.number("allowed_downloads")?.toInt(), user?.flag("vip") == true)
        }

        /** The answer of `/download`, null if it isn't one. */
        internal fun parseLink(json: String): DownloadLink.Link? {
            val root = runCatching { JsonParser.parseString(json) }.getOrNull()?.obj() ?: return null
            val url = root.text("link")?.takeIf(::isOpenSubtitlesUrl) ?: return null
            return DownloadLink.Link(
                url = url,
                fileName = root.text("file_name"),
                remaining = root.number("remaining")?.toInt(),
                resetAt = root.text("reset_time_utc")?.let { runCatching { Instant.parse(it) }.getOrNull() },
            )
        }

        /** Whether the answer with [read] subtitles has all of them: OpenSubtitles tells how many there are. */
        internal fun isComplete(json: String, read: Int): Boolean {
            val root = runCatching { JsonParser.parseString(json) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return true
            val total = root["total_count"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: return true
            return total <= read
        }

        /** The subtitles of an answer of `/subtitles`, null if it isn't one. */
        internal fun parse(json: String): List<SubtitleMatch>? {
            val root = runCatching { JsonParser.parseString(json) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val data = root["data"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
            return data.mapNotNull { item -> item.obj()?.get("attributes")?.obj()?.let(::match) }
        }

        private fun match(attributes: JsonObject): SubtitleMatch? {
            val language = attributes.text("language")?.lowercase() ?: return null
            val feature = attributes["feature_details"]?.obj()
            val episode = feature?.let { details ->
                val season = details.number("season_number")?.toInt()
                val number = details.number("episode_number")?.toInt()
                if (season != null && number != null) String.format(java.util.Locale.ROOT, " S%02dE%02d", season, number) else ""
            } ?: ""
            val title = feature?.let { it.text("parent_title") ?: it.text("title") }
            return SubtitleMatch(
                language = language,
                release = attributes.text("release"),
                hearingImpaired = attributes.flag("hearing_impaired"),
                foreignPartsOnly = attributes.flag("foreign_parts_only"),
                downloadCount = attributes.number("download_count")?.toInt() ?: 0,
                hashMatch = attributes.flag("moviehash_match"),
                fileId = attributes["files"]?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()?.obj()?.number("file_id")?.toLong(),
                feature = title?.let { it + episode },
            )
        }

        private fun JsonElement.obj(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject

        private fun JsonObject.text(name: String): String? =
            this[name]?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

        private fun JsonObject.flag(name: String): Boolean =
            this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true

        private fun JsonObject.number(name: String): Double? =
            this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
    }
}
