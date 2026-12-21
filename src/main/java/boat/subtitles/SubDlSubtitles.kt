package boat.subtitles

import boat.core.HttpHelper
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.resilience4j.ratelimiter.RateLimiter
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/**
 * The subtitles of SubDL (subdl.com) for movies and episodes by their id: a movie by its TMDB id, an episode by the
 * IMDb or TMDB id of its series. They were made for a named release and are found by id: synced to the video before they
 * are kept ([SubtitleSync]). It needs an api key (`SUBDL_APIKEY`, free with an account), which limits the searches and
 * downloads of a day: a refusal (403) says the key is wrong or the day is used up, and the provider is left out until
 * the next lookup or download run.
 *
 * Its files are zip archives with the subtitle in them; season packs and archives with more than one subtitle (a movie
 * on two discs) are left out. One request a second; the key goes in the search request and, as `x-api-key`, only to
 * the download host of SubDL.
 */
internal class SubDlSubtitles(
    private val apiKey: String,
    private val transport: ProviderTransport,
    private val rateLimiter: RateLimiter = SubtitleProviders.rateLimiter(SubtitleProviders.SUBDL, REQUESTS_PER_SECOND),
) : SubtitleProvider {
    constructor(apiKey: String, httpHelper: HttpHelper) : this(apiKey, ProviderTransport.of(httpHelper))

    override val name = SubtitleProviders.SUBDL

    override fun searchById(query: SubtitleQuery, languages: Collection<String>): SubtitleSearch {
        val wanted = languages.mapNotNull { language -> code(language)?.let { it to language } }.toMap()
        if (wanted.isEmpty()) return SubtitleSearch.Found(emptyList())
        val url = searchUrl(query, wanted.keys) ?: return SubtitleSearch.Found(emptyList())
        if (!rateLimiter.acquirePermission()) return SubtitleSearch.Failed("gave up waiting for the turn of a request to SubDL")
        val response = transport.get(url, mapOf("User-Agent" to OpenSubtitles.USER_AGENT, "Accept" to "application/json"))
        return when (response.status) {
            in 200..299 -> parse(response.page, wanted, query)?.let { SubtitleSearch.Found(it) }
                ?: SubtitleSearch.Failed("the answer of SubDL can't be read")
            // not found is an answer without subtitles
            404 -> SubtitleSearch.Found(emptyList())
            401, 403 -> SubtitleSearch.Refused(response.status)
            429 -> SubtitleSearch.RateLimited(response.retryAfterSeconds)
            0 -> SubtitleSearch.Failed("no answer from SubDL")
            else -> SubtitleSearch.Failed("SubDL answered with HTTP ${response.status}")
        }
    }

    override fun fetch(url: String): Fetched {
        if (!isDownloadUrl(url)) return Fetched.Failed("$url isn't a file of SubDL")
        if (!rateLimiter.acquirePermission()) return Fetched.Failed("gave up waiting for the turn of a request to SubDL")
        val response = transport.bytes(url, mapOf("User-Agent" to OpenSubtitles.USER_AGENT, "x-api-key" to apiKey))
            ?: return Fetched.Failed("no answer from SubDL")
        return when (response.status) {
            200 -> when (val file = unpack(response.body)) {
                null -> Fetched.Gone
                else -> Fetched.File(file.second, file.first)
            }
            404, 410 -> Fetched.Gone
            401, 403, 429 -> Fetched.LimitReached("SubDL refused the download (HTTP ${response.status}): the daily limit of SUBDL_APIKEY is used up or the key is wrong")
            else -> Fetched.Failed("SubDL answered the download with HTTP ${response.status}")
        }
    }

    /** The search of [query] in the SubDL [codes], null for a query SubDL can't be asked. The key is a parameter. */
    internal fun searchUrl(query: SubtitleQuery, codes: Collection<String>): String? {
        val parameters = linkedMapOf("api_key" to apiKey, "languages" to codes.sorted().joinToString(","), "subs_per_page" to "30", "releases" to "1")
        when (query) {
            is SubtitleQuery.Movie -> { parameters["type"] = "movie"; parameters["tmdb_id"] = query.tmdbId.toString() }
            is SubtitleQuery.EpisodeByTmdb -> episode(parameters, "tmdb_id", query.tmdbId.toString(), query.season, query.episode)
            is SubtitleQuery.EpisodeByImdb -> episode(parameters, "imdb_id", imdbId(query.imdbId) ?: return null, query.season, query.episode)
            is SubtitleQuery.EpisodeByTvdb -> episode(parameters, "imdb_id", query.imdbId?.let(::imdbId) ?: return null, query.season, query.episode)
        }
        return "$API_URL?" + parameters.entries.joinToString("&") { (name, value) -> name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8).replace("%2C", ",") }
    }

    private fun episode(parameters: MutableMap<String, String>, idName: String, id: String, season: Int, episode: Int) {
        parameters["type"] = "tv"
        parameters[idName] = id
        parameters["season_number"] = season.toString()
        parameters["episode_number"] = episode.toString()
    }

    companion object {
        internal const val REQUESTS_PER_SECOND = 1L
        internal const val API_URL = "https://api.subdl.com/api/v1/subtitles"
        private const val DOWNLOAD_HOST = "dl.subdl.com"
        private const val DOWNLOAD_URL = "https://$DOWNLOAD_HOST"
        private const val MAX_SUBTITLE_BYTES = 16 * 1024 * 1024
        private const val MAX_ENTRIES = 50

        /** The subtitles in text, those written next to a video (no images such as idx and sup). */
        private val TEXT_SUBTITLES = setOf("srt", "ass", "ssa", "vtt", "sub")

        /** The two letter codes SubDL has subtitles in, as it writes them (in capitals). */
        private val CODES = setOf(
            "ar", "da", "nl", "en", "fa", "fi", "fr", "id", "it", "no", "ro", "es", "sv", "vi", "sq", "az", "be", "bn",
            "bs", "bg", "my", "ca", "zh", "hr", "cs", "eo", "et", "ka", "de", "el", "kl", "he", "hi", "hu", "is", "ja",
            "ko", "ku", "lv", "lt", "mk", "ms", "ml", "pl", "pt", "ru", "sr", "si", "sk", "sl", "tl", "ta", "te", "th",
            "tr", "uk", "ur", "hy", "kk", "ky", "km", "kn", "mn", "eu", "gl", "ga", "jv", "su",
        )

        /** The code SubDL has for the two letter [language] ("EN"), null if it has no subtitles in it. */
        internal fun code(language: String): String? = language.lowercase().takeIf { it in CODES }?.uppercase()

        /** "tt0000042" for "tt42" and "42", null if it isn't an IMDb id. */
        private fun imdbId(id: String): String? =
            id.removePrefix("tt").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.let { "tt" + it.padStart(7, '0') }

        internal fun isDownloadUrl(url: String): Boolean =
            runCatching { java.net.URI(url) }.getOrNull()?.let { it.scheme == "https" && it.host.equals(DOWNLOAD_HOST, ignoreCase = true) && it.port == -1 } == true

        /**
         * The subtitles of an answer of the search in the languages [wanted] (by the code of SubDL), null if it isn't
         * one. Season packs and the subtitles of another episode are left out.
         */
        internal fun parse(json: String, wanted: Map<String, String>, query: SubtitleQuery): List<SubtitleMatch>? {
            val root = runCatching { JsonParser.parseString(json) }.getOrNull()?.obj() ?: return null
            // "can't find" is an answer without subtitles
            if (root["status"]?.takeIf { it.isJsonPrimitive }?.asBoolean == false) return emptyList()
            val subtitles = root["subtitles"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
            val episode = when (query) {
                is SubtitleQuery.EpisodeByTmdb -> query.season to query.episode
                is SubtitleQuery.EpisodeByImdb -> query.season to query.episode
                is SubtitleQuery.EpisodeByTvdb -> query.season to query.episode
                is SubtitleQuery.Movie -> null
            }
            val feature = root["results"]?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()?.obj()?.text("name")?.let { name ->
                episode?.let { (season, number) -> String.format(java.util.Locale.ROOT, "%s S%02dE%02d", name, season, number) } ?: name
            }
            return subtitles.mapNotNull { it.obj() }.mapNotNull { subtitle ->
                val language = subtitle.text("language")?.uppercase()?.let(wanted::get) ?: return@mapNotNull null
                if (subtitle.flag("full_season") || !isOf(subtitle, episode)) return@mapNotNull null
                val path = subtitle.text("url") ?: return@mapNotNull null
                val url = (if (path.startsWith("/")) DOWNLOAD_URL + path else path).takeIf(::isDownloadUrl) ?: return@mapNotNull null
                SubtitleMatch(
                    language = language,
                    release = subtitle.text("release_name"),
                    hearingImpaired = subtitle.flag("hi"),
                    foreignPartsOnly = false,
                    downloadCount = 0,
                    hashMatch = false,
                    fileId = null,
                    feature = feature,
                    provider = SubtitleProviders.SUBDL,
                    url = url,
                )
            }
        }

        /** Whether [subtitle] is of the season and episode asked for (if it tells), and of no other episode as well. */
        private fun isOf(subtitle: JsonObject, episode: Pair<Int, Int>?): Boolean {
            if (episode == null) return true
            val (season, number) = episode
            if (subtitle.number("season")?.let { it != season } == true) return false
            val from = subtitle.number("episode_from")
            val to = subtitle.number("episode_end")
            if (from != null && to != null && from != to) return false
            val single = subtitle.number("episode") ?: from
            return single == null || single == number
        }

        /**
         * The subtitle file in the zip archive [bytes] (its name and content), the [bytes] themselves if they aren't an
         * archive. Null if there is no subtitle in it or more than one, or it is too large.
         */
        internal fun unpack(bytes: ByteArray): Pair<String, ByteArray>? {
            if (bytes.size < 4 || bytes[0] != 'P'.code.toByte() || bytes[1] != 'K'.code.toByte()) {
                return bytes.takeIf { it.isNotEmpty() && it.size <= MAX_SUBTITLE_BYTES }?.let { "subtitle.srt" to it }
            }
            return runCatching {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                    var found: Pair<String, ByteArray>? = null
                    var entries = 0
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (++entries > MAX_ENTRIES) return null
                        val name = entry.name.substringAfterLast('/')
                        if (entry.isDirectory || name.substringAfterLast('.', "").lowercase() !in TEXT_SUBTITLES) continue
                        if (found != null) return null
                        val content = zip.readNBytes(MAX_SUBTITLE_BYTES + 1)
                        if (content.size > MAX_SUBTITLE_BYTES) return null
                        found = name to content
                    }
                    found
                }
            }.getOrNull()
        }

        private fun JsonElement.obj(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject

        private fun JsonObject.text(name: String): String? =
            this[name]?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

        private fun JsonObject.flag(name: String): Boolean =
            this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true

        private fun JsonObject.number(name: String): Int? =
            this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
    }
}
