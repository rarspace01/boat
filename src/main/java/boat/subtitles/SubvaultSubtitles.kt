package boat.subtitles

import boat.core.HttpHelper
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.resilience4j.ratelimiter.RateLimiter
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The subtitles of an episode on Subvault (api.subvault.tv, Gestdown before), which keeps the ones of Addic7ed and
 * gives them out without an account, an api key or a daily limit. It knows a series by its TVDB id, which is what the
 * folder of a series has ("{tvdb-…}"), and the subtitles by the release they were made for ("BluRay-GROUP"): they are
 * found by id, timed on that release, and synced to the video ([SubtitleSync]). No movies.
 *
 * A series is asked for once ([shows] keeps what Subvault calls it), then one request per episode and language; two
 * requests a second. Subvault answers 423 while it still fetches the subtitles of an episode from Addic7ed: that one is
 * asked for again by the next lookup.
 */
internal class SubvaultSubtitles(
    private val transport: ProviderTransport,
    private val rateLimiter: RateLimiter = SubtitleProviders.rateLimiter(SubtitleProviders.SUBVAULT, REQUESTS_PER_SECOND),
) : SubtitleProvider {
    constructor(httpHelper: HttpHelper) : this(ProviderTransport.of(httpHelper))

    override val name = SubtitleProviders.SUBVAULT

    internal data class Show(val id: String, val name: String?)

    /** What Subvault calls the series of a TVDB id, empty if it doesn't have it. */
    private val shows = ConcurrentHashMap<Long, List<Show>>()

    override fun searchById(query: SubtitleQuery, languages: Collection<String>): SubtitleSearch {
        if (query !is SubtitleQuery.EpisodeByTvdb) return SubtitleSearch.Found(emptyList())
        val wanted = languages.mapNotNull { language -> LANGUAGES[language.lowercase()]?.let { language to it } }
        if (wanted.isEmpty()) return SubtitleSearch.Found(emptyList())
        val series = shows[query.tvdbId] ?: when (val lookup = lookUpShows(query.tvdbId)) {
            is ShowLookup.Found -> lookup.shows.also { shows[query.tvdbId] = it }
            is ShowLookup.Failed -> return lookup.search
        }
        val matches = mutableListOf<SubtitleMatch>()
        for (show in series) for ((language, languageName) in wanted) {
            val response = get(subtitlesUrl(show.id, query.season, query.episode, languageName))
                ?: return SubtitleSearch.Failed("gave up waiting for the turn of a request to Subvault")
            when (response.status) {
                in 200..299 -> matches += parseSubtitles(response.page, language, feature(show, query))
                    ?: return SubtitleSearch.Failed("the answer of Subvault can't be read")
                404 -> {}
                else -> return failed(response)
            }
        }
        return SubtitleSearch.Found(matches.distinctBy { it.url })
    }

    private sealed interface ShowLookup {
        data class Found(val shows: List<Show>) : ShowLookup
        data class Failed(val search: SubtitleSearch) : ShowLookup
    }

    private fun lookUpShows(tvdbId: Long): ShowLookup {
        val response = get("$BASE_URL/shows/external/tvdb/$tvdbId")
            ?: return ShowLookup.Failed(SubtitleSearch.Failed("gave up waiting for the turn of a request to Subvault"))
        return when (response.status) {
            in 200..299 -> parseShows(response.page)?.let { ShowLookup.Found(it) }
                ?: ShowLookup.Failed(SubtitleSearch.Failed("the answer of Subvault can't be read"))
            404 -> ShowLookup.Found(emptyList())
            else -> ShowLookup.Failed(failed(response))
        }
    }

    override fun fetch(url: String): Fetched {
        if (!isSubvaultUrl(url)) return Fetched.Failed("$url isn't a file of Subvault")
        if (!rateLimiter.acquirePermission()) return Fetched.Failed("gave up waiting for the turn of a request to Subvault")
        val response = transport.bytes(url, mapOf("User-Agent" to OpenSubtitles.USER_AGENT)) ?: return Fetched.Failed("no answer from Subvault")
        return when (response.status) {
            200 -> if (response.body.isEmpty()) Fetched.Gone else Fetched.File(response.body, "subtitle.srt")
            404, 410 -> Fetched.Gone
            else -> Fetched.Failed("Subvault answered the download with HTTP ${response.status}")
        }
    }

    private fun get(url: String): HttpHelper.PageResponse? {
        if (!rateLimiter.acquirePermission()) return null
        return transport.get(url, mapOf("User-Agent" to OpenSubtitles.USER_AGENT, "Accept" to "application/json"))
    }

    private fun failed(response: HttpHelper.PageResponse): SubtitleSearch = when (response.status) {
        423 -> SubtitleSearch.Failed("Subvault is still fetching the subtitles from Addic7ed")
        429 -> SubtitleSearch.RateLimited(response.retryAfterSeconds)
        0 -> SubtitleSearch.Failed("no answer from Subvault")
        else -> SubtitleSearch.Failed("Subvault answered with HTTP ${response.status}")
    }

    private fun feature(show: Show, query: SubtitleQuery.EpisodeByTvdb) =
        show.name?.let { String.format(Locale.ROOT, "%s S%02dE%02d", it, query.season, query.episode) }

    companion object {
        internal const val REQUESTS_PER_SECOND = 2L
        private const val HOST = "api.subvault.tv"
        internal const val BASE_URL = "https://$HOST"

        /** The languages of Subvault by their two letter code, as it names them (those of Addic7ed). */
        internal val LANGUAGES = mapOf(
            "ar" to "Arabic", "az" to "Azerbaijani", "bn" to "Bengali", "bs" to "Bosnian", "bg" to "Bulgarian",
            "ca" to "Català", "cs" to "Czech", "da" to "Danish", "de" to "German", "el" to "Greek", "en" to "English",
            "eu" to "Euskera", "fa" to "Persian", "fi" to "Finnish", "fr" to "French", "gl" to "Galego", "he" to "Hebrew",
            "hr" to "Croatian", "hu" to "Hungarian", "hy" to "Armenian", "id" to "Indonesian", "it" to "Italian",
            "ja" to "Japanese", "ko" to "Korean", "mk" to "Macedonian", "ms" to "Malay", "nl" to "Dutch", "no" to "Norwegian",
            "nb" to "Norwegian", "pl" to "Polish", "pt" to "Portuguese", "ro" to "Romanian", "ru" to "Russian",
            "sk" to "Slovak", "sl" to "Slovenian", "es" to "Spanish", "sq" to "Albanian", "sr" to "Serbian",
            "sv" to "Swedish", "th" to "Thai", "tr" to "Turkish", "uk" to "Ukrainian", "vi" to "Vietnamese",
            "zh" to "Chinese (Simplified)",
        )

        internal fun isSubvaultUrl(url: String): Boolean =
            runCatching { java.net.URI(url) }.getOrNull()?.let { it.scheme == "https" && it.host.equals(HOST, ignoreCase = true) && it.port == -1 } == true

        internal fun subtitlesUrl(showId: String, season: Int, episode: Int, languageName: String) =
            "$BASE_URL/subtitles/get/${encode(showId)}/$season/$episode/${encode(languageName)}"

        private fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

        /** The series of an answer of `/shows/external/tvdb/…`, null if it isn't one. */
        internal fun parseShows(json: String): List<Show>? {
            val root = runCatching { JsonParser.parseString(json) }.getOrNull()?.obj() ?: return null
            val shows = root["shows"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
            return shows.mapNotNull { it.obj() }.mapNotNull { show -> show.text("id")?.let { Show(it, show.text("name")) } }
        }

        /**
         * The subtitles in [language] of an answer of `/subtitles/get/…`, null if it isn't one. The ones still being
         * made on Addic7ed (not `completed`) and those with a download elsewhere are left out.
         */
        internal fun parseSubtitles(json: String, language: String, feature: String?): List<SubtitleMatch>? {
            val root = runCatching { JsonParser.parseString(json) }.getOrNull()?.obj() ?: return null
            val subtitles = root["matchingSubtitles"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
            return subtitles.mapNotNull { it.obj() }.filter { it.flag("completed") }.mapNotNull { subtitle ->
                val uri = subtitle.text("downloadUri") ?: return@mapNotNull null
                val url = (if (uri.startsWith("/")) BASE_URL + uri else uri).takeIf(::isSubvaultUrl) ?: return@mapNotNull null
                SubtitleMatch(
                    language = language,
                    release = subtitle.text("version"),
                    hearingImpaired = subtitle.flag("hearingImpaired"),
                    foreignPartsOnly = false,
                    downloadCount = subtitle["downloadCount"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0,
                    hashMatch = false,
                    fileId = null,
                    feature = feature,
                    provider = SubtitleProviders.SUBVAULT,
                    url = url,
                )
            }
        }

        private fun JsonElement.obj(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject

        private fun JsonObject.text(name: String): String? =
            this[name]?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

        private fun JsonObject.flag(name: String): Boolean =
            this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true
    }
}
