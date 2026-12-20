package boat.subtitles

import boat.core.BoatSettings
import boat.core.HttpHelper
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** A subtitle OpenSubtitles has for a video. [hashMatch] if it was uploaded with the hash of this very file. */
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
)

/** What a search gave. */
sealed interface SubtitleSearch {
    data class Found(val matches: List<SubtitleMatch>) : SubtitleSearch

    /** Too many requests (429): try again after [retryAfterSeconds] if OpenSubtitles says it. */
    data class RateLimited(val retryAfterSeconds: Long?) : SubtitleSearch

    /** The api key was refused (401, 403): no other search can work either. */
    data class Refused(val status: Int) : SubtitleSearch

    /** No answer, or one which can't be read: says nothing about the video. */
    data class Failed(val reason: String) : SubtitleSearch
}

/**
 * The search of the OpenSubtitles.com REST api by the hash of a video ([OpenSubtitlesHash]). A search doesn't count
 * against the daily download limit of the account, only the api key (`OPENSUBTITLES_APIKEY`) is needed for it. The
 * requests are only sent one at a time by [SubtitleLookupService], OpenSubtitles allows about 40 in 10 seconds.
 */
@Component
class OpenSubtitles internal constructor(
    private val apiKey: () -> String?,
    private val fetch: (url: String, headers: Map<String, String>) -> HttpHelper.PageResponse,
) {
    @Autowired
    constructor(settings: BoatSettings, httpHelper: HttpHelper) : this({ settings.openSubtitlesApiKey }, httpHelper::getPageResponse)

    val isConfigured: Boolean get() = apiKey() != null

    /** The subtitles in [languages] (two letter codes) uploaded with the hash [hash], the others are left out. */
    fun searchByHash(hash: String, languages: Collection<String>): SubtitleSearch {
        val key = apiKey() ?: return SubtitleSearch.Refused(0)
        val response = fetch(searchUrl(hash, languages), mapOf("Api-Key" to key, "User-Agent" to USER_AGENT, "Accept" to "application/json"))
        return when (response.status) {
            in 200..299 -> parse(response.page)?.let { matches -> SubtitleSearch.Found(matches.filter { it.hashMatch }) }
                ?: SubtitleSearch.Failed("the answer of OpenSubtitles can't be read")
            429 -> SubtitleSearch.RateLimited(response.retryAfterSeconds)
            401, 403 -> SubtitleSearch.Refused(response.status)
            0 -> SubtitleSearch.Failed("no answer from OpenSubtitles")
            else -> SubtitleSearch.Failed("OpenSubtitles answered with HTTP ${response.status}")
        }
    }

    companion object {
        const val API_URL = "https://api.opensubtitles.com/api/v1"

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

        private fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("%2C", ",")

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
