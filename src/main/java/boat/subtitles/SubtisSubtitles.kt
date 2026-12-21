package boat.subtitles

import boat.core.HttpHelper
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.resilience4j.ratelimiter.RateLimiter

/**
 * The Spanish subtitles of Subtis (api.subt.is) for movies, without an account or an api key: it knows a video by the
 * hash of OpenSubtitles, and else by the size of its file. A subtitle found by the hash is a hash match. One found by the
 * size was made for a file of the same size, most likely the same release, but that isn't certain: it is a subtitle
 * found by id ([SubtitleMatch.hashMatch] false), synced and checked like those ([SubtitleSync]). Subtis has one subtitle
 * per video. Two requests a second.
 */
internal class SubtisSubtitles(
    private val transport: ProviderTransport,
    private val rateLimiter: RateLimiter = SubtitleProviders.rateLimiter(SubtitleProviders.SUBTIS, REQUESTS_PER_SECOND),
) : SubtitleProvider {
    constructor(httpHelper: HttpHelper) : this(ProviderTransport.of(httpHelper))

    override val name = SubtitleProviders.SUBTIS

    override fun searchByHash(hash: String, size: Long, languages: Collection<String>): SubtitleSearch {
        if (languages.none { it.equals(LANGUAGE, ignoreCase = true) }) return SubtitleSearch.Found(emptyList())
        val byHash = find("$API_URL/subtitle/find/file/hash/${hash.lowercase().filter { it.isLetterOrDigit() }}", hashMatch = true)
        if (byHash !is SubtitleSearch.Found || byHash.matches.isNotEmpty() || size <= 0) return byHash
        return find("$API_URL/subtitle/find/file/bytes/$size", hashMatch = false)
    }

    private fun find(url: String, hashMatch: Boolean): SubtitleSearch {
        if (!rateLimiter.acquirePermission()) return SubtitleSearch.Failed("gave up waiting for the turn of a request to Subtis")
        val response = transport.get(url, mapOf("User-Agent" to OpenSubtitles.USER_AGENT, "Accept" to "application/json"))
        return when (response.status) {
            in 200..299 -> parse(response.page, hashMatch)?.let { SubtitleSearch.Found(listOf(it)) }
                ?: SubtitleSearch.Failed("the answer of Subtis can't be read")
            404 -> SubtitleSearch.Found(emptyList())
            429 -> SubtitleSearch.RateLimited(response.retryAfterSeconds)
            0 -> SubtitleSearch.Failed("no answer from Subtis")
            else -> SubtitleSearch.Failed("Subtis answered with HTTP ${response.status}")
        }
    }

    override fun fetch(url: String): Fetched {
        if (!isSubtisUrl(url)) return Fetched.Failed("$url isn't a file of Subtis")
        if (!rateLimiter.acquirePermission()) return Fetched.Failed("gave up waiting for the turn of a request to Subtis")
        // the link redirects to where Subtis keeps the files
        val response = transport.bytes(url, mapOf("User-Agent" to OpenSubtitles.USER_AGENT)) ?: return Fetched.Failed("no answer from Subtis")
        return when (response.status) {
            200 -> if (response.body.isEmpty()) Fetched.Gone else Fetched.File(response.body, "subtitle.srt")
            404, 410 -> Fetched.Gone
            429 -> Fetched.LimitReached("Subtis asked to slow down")
            else -> Fetched.Failed("Subtis answered the download with HTTP ${response.status}")
        }
    }

    companion object {
        internal const val REQUESTS_PER_SECOND = 2L
        private const val HOST = "api.subt.is"
        internal const val API_URL = "https://$HOST/v1"

        /** Subtis only has Spanish subtitles. */
        internal const val LANGUAGE = "es"

        internal fun isSubtisUrl(url: String): Boolean =
            runCatching { java.net.URI(url) }.getOrNull()?.let { it.scheme == "https" && it.host.equals(HOST, ignoreCase = true) && it.port == -1 } == true

        /**
         * The subtitle of an answer of `/subtitle/find/file/…`, null if it isn't one. The release is the name of the
         * video file it was made for, which tells it apart best ([SubtitleQueries.similarity]).
         */
        internal fun parse(json: String, hashMatch: Boolean): SubtitleMatch? {
            val root = runCatching { JsonParser.parseString(json) }.getOrNull()?.obj() ?: return null
            val subtitle = root["subtitle"]?.obj() ?: return null
            val url = subtitle.text("subtitle_link")?.takeIf(::isSubtisUrl) ?: return null
            val title = root["title"]?.obj()
            val feature = title?.text("title_name")?.let { name -> title.number("year")?.let { "$name (${it.toInt()})" } ?: name }
            return SubtitleMatch(
                language = LANGUAGE,
                release = subtitle.text("title_file_name")?.substringBeforeLast('.') ?: root["release_group"]?.obj()?.text("release_group_name"),
                hearingImpaired = false,
                foreignPartsOnly = false,
                downloadCount = subtitle.number("queried_times")?.toInt() ?: 0,
                hashMatch = hashMatch,
                fileId = null,
                feature = feature,
                provider = SubtitleProviders.SUBTIS,
                url = url,
            )
        }

        private fun JsonElement.obj(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject

        private fun JsonObject.text(name: String): String? =
            this[name]?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

        private fun JsonObject.number(name: String): Double? =
            this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
    }
}
