package boat.media

import boat.core.BoatSettings
import boat.core.Formatting.urlEncode
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

@Service
class TheTVDBService internal constructor(
    private val httpHelper: HttpHelper,
    private val nanoTime: () -> Long,
    private val settings: BoatSettings = BoatSettings(),
) {

    @Autowired
    constructor(httpHelper: HttpHelper, settings: BoatSettings) : this(httpHelper, System::nanoTime, settings)

    /** For tests, with the settings of boat.cfg. */
    constructor(httpHelper: HttpHelper) : this(httpHelper, System::nanoTime)

    private val logger by LoggerDelegate()
    private val baseUrl = "https://api4.thetvdb.com/v4"
    private var token: String? = null

    /** After a failed login the next one waits, 1 minute, doubling up to 30 minutes. */
    private var failedLogins = 0
    private var nextLoginNanos = 0L

    private fun login(): String? {
        val apiKey = settings.tvdbApiKey
        if (apiKey == null) {
            logger.warn("TVDB_APIKEY not found")
            return null
        }
        val body = "{\"apikey\": \"$apiKey\"}"
        val response = httpHelper.getPage("$baseUrl/login", body)
        return try {
            val jsonRoot = JsonParser.parseString(response)
            val data = jsonRoot.asJsonObject["data"]
            val tokenElement = data.asJsonObject["token"]
            tokenElement.asString
        } catch (e: Exception) {
            logger.warn("Failed to login to TVDB: {}", e.message)
            null
        }
    }

    @Synchronized
    private fun resetToken() {
        token = null
    }

    // the media proxy cache refresh searches in parallel, they share one login
    @Synchronized
    private fun getToken(): String? {
        if (token == null) {
            val now = nanoTime()
            if (failedLogins > 0 && now - nextLoginNanos < 0) return null
            token = login()
            if (token == null) {
                failedLogins++
                val pauseMinutes = (1L shl (failedLogins - 1).coerceAtMost(5)).coerceAtMost(MAX_LOGIN_PAUSE_MINUTES)
                nextLoginNanos = now + TimeUnit.MINUTES.toNanos(pauseMinutes)
                logger.warn("TVDB login failed {} times, next try in {} min", failedLogins, pauseMinutes)
            } else {
                failedLogins = 0
            }
        }
        return token
    }

    /** An empty answer is also what an expired token gets (HTTP 401), the next request logs in again. */
    private fun resetTokenIfEmpty(pageContent: String?): String? {
        if (pageContent.isNullOrBlank()) resetToken()
        return pageContent
    }

    /**
     * Null if TVDB gave no usable answer (login or search failed), which is something else than no results. Without
     * an api key TVDB is not used, that is no failure.
     */
    fun search(name: String?): List<MediaItem>? {
        return name?.let {
            if (settings.tvdbApiKey == null) return emptyList()
            val jwtToken = getToken() ?: return null
            val headers = mapOf("Authorization" to "Bearer $jwtToken")
            val queries = mutableListOf(name)
            if (name.matches("^[a-zA-Z]{2,6}$".toRegex())) {
                val dotted = name.toCharArray().joinToString(".")
                queries.add(dotted)
                queries.add("$dotted.")
            } else if (name.contains(".")) {
                val withoutDots = name.replace(".", "")
                if (withoutDots.isNotBlank() && withoutDots != name) {
                    queries.add(withoutDots)
                }
            }
            val results = mutableListOf<MediaItem>()
            for (q in queries.distinct()) {
                val url = "$baseUrl/search?q=${urlEncode(q)}&type=series"
                val items = parseResponsePage(httpHelper.getPage(url, null, headers))
                if (items == null) {
                    // the token might have expired, login again next time
                    resetToken()
                    return null
                }
                results.addAll(items)
            }
            results.distinctBy { (it.id ?: "") + it.title + it.year }
        } ?: emptyList()
    }

    fun search(name: String?, year: Int): List<MediaItem>? {
        return search(name)
    }

    fun parseResponsePage(pageContent: String?): List<MediaItem>? {
        if (pageContent.isNullOrBlank()) {
            return null
        }
        val mediaItems: MutableList<MediaItem> = ArrayList()
        try {
            val jsonRoot = JsonParser.parseString(pageContent)
            if (!jsonRoot.isJsonObject) return emptyList()
            val data = jsonRoot.asJsonObject["data"]
            if (data == null || !data.isJsonArray) return emptyList()
            val jsonArray = data.asJsonArray
            jsonArray.forEach(Consumer { jsonMedia: JsonElement ->
                parseMediaObject(jsonMedia.asJsonObject)?.let { mediaItems.add(it) }
            })
        } catch (e: Exception) {
            logger.warn("Error parsing TVDB response: {}", e.message)
        }
        return mediaItems
    }

    fun findById(id: String): MediaItem? {
        val jwtToken = getToken() ?: return null
        val headers = mapOf("Authorization" to "Bearer $jwtToken")
        val url = "$baseUrl/series/${urlEncode(id)}/extended?meta=translations&short=true"
        return parseSeriesPage(resetTokenIfEmpty(httpHelper.getPage(url, null, headers)))
    }

    /** The language a movie was made in ("en"), null if TVDB doesn't know it. [findById] only knows the series. */
    fun movieOriginalLanguage(id: String): String? {
        val jwtToken = getToken() ?: return null
        return parseOriginalLanguage(resetTokenIfEmpty(httpHelper.getPage("$baseUrl/movies/${urlEncode(id)}/extended?short=true", null, mapOf("Authorization" to "Bearer $jwtToken"))))
    }

    fun parseOriginalLanguage(pageContent: String?): String? = runCatching {
        OriginalLanguage.code(JsonParser.parseString(pageContent).asJsonObject["data"].asJsonObject["originalLanguage"].asString)
    }.getOrNull()

    /** The names of the official seasons (aired order) of a series by their number, empty if TVDB has none. */
    fun seasonNames(id: String): Map<Int, String> {
        val jwtToken = getToken() ?: return emptyMap()
        val headers = mapOf("Authorization" to "Bearer $jwtToken")
        val url = "$baseUrl/series/${urlEncode(id)}/extended?meta=translations&short=true"
        return parseSeasonNames(resetTokenIfEmpty(httpHelper.getPage(url, null, headers)))
    }

    fun parseSeasonNames(pageContent: String?): Map<Int, String> {
        if (pageContent.isNullOrBlank()) return emptyMap()
        return try {
            val seasons = JsonParser.parseString(pageContent).asJsonObject["data"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("seasons")
                ?.takeIf { it.isJsonArray } ?: return emptyMap()
            seasons.asJsonArray.mapNotNull { element ->
                val season = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val isOfficial = season["type"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("type")?.takeIf { !it.isJsonNull }?.asString == "official"
                val number = season["number"]?.takeIf { isOfficial && !it.isJsonNull }?.asInt?.takeIf { it > 0 } ?: return@mapNotNull null
                val name = season["name"]?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                number to name
            }.toMap()
        } catch (e: Exception) {
            logger.warn("Error parsing TVDB seasons response: {}", e.message)
            emptyMap()
        }
    }

    /** The runtimes in minutes by episode number of a season (aired order) of a series, empty if TVDB doesn't know them. */
    fun episodeRuntimes(id: String, season: Int): Map<Int, Int> {
        val jwtToken = getToken() ?: return emptyMap()
        val headers = mapOf("Authorization" to "Bearer $jwtToken")
        val url = "$baseUrl/series/${urlEncode(id)}/episodes/default?season=$season&page=0"
        return parseEpisodeRuntimes(resetTokenIfEmpty(httpHelper.getPage(url, null, headers)), season)
    }

    /**
     * An episode of the aired order with its number within the season, its absolute number counted over all seasons and
     * the day it first aired, if TVDB has them.
     */
    data class EpisodeNumbers(val season: Int, val episode: Int, val absolute: Int?, val aired: LocalDate? = null)

    /** All episodes of the aired order (no specials) of a series with their absolute numbers, empty if TVDB doesn't know them. */
    fun episodeNumberTable(id: String): List<EpisodeNumbers> {
        val jwtToken = getToken() ?: return emptyList()
        val headers = mapOf("Authorization" to "Bearer $jwtToken")
        val result = mutableListOf<EpisodeNumbers>()
        for (page in 0 until MAX_EPISODE_PAGES) {
            val url = "$baseUrl/series/${urlEncode(id)}/episodes/default?page=$page"
            val (episodes, hasNext) = parseEpisodeTable(resetTokenIfEmpty(httpHelper.getPage(url, null, headers))) ?: break
            result += episodes
            if (!hasNext) break
        }
        return result
    }

    /** The German name of a series and its German aliases, empty if TVDB has none. */
    fun germanNames(id: String): List<String> {
        val jwtToken = getToken() ?: return emptyList()
        return parseTranslation(httpHelper.getPage("$baseUrl/series/${urlEncode(id)}/translations/deu", null, mapOf("Authorization" to "Bearer $jwtToken")))
    }

    fun parseTranslation(pageContent: String?): List<String> {
        if (pageContent.isNullOrBlank()) return emptyList()
        return try {
            val data = JsonParser.parseString(pageContent).asJsonObject["data"].asJsonObject
            val aliases = data["aliases"]?.takeIf { it.isJsonArray }?.asJsonArray?.toList().orEmpty()
            (listOf(data["name"]) + aliases).filter { it != null && it.isJsonPrimitive }.map { it.asString }.filter { it.isNotBlank() }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** An episode of the aired order with its [names], the German one first if TVDB has it, then the original one. */
    data class EpisodeTitle(val season: Int, val episode: Int, val names: List<String>, val aired: LocalDate? = null)

    /** All episodes of the aired order (no specials) of a series with their names, empty if TVDB doesn't know them. */
    fun episodeTitles(id: String): List<EpisodeTitle> {
        val german = episodeTitles(id, "/deu").associateBy { it.season to it.episode }
        val original = episodeTitles(id, "")
        return original.map { it.copy(names = (german[it.season to it.episode]?.names.orEmpty() + it.names).distinct()) }.ifEmpty { german.values.toList() }
    }

    private fun episodeTitles(id: String, language: String): List<EpisodeTitle> {
        val jwtToken = getToken() ?: return emptyList()
        val headers = mapOf("Authorization" to "Bearer $jwtToken")
        val result = mutableListOf<EpisodeTitle>()
        for (page in 0 until MAX_EPISODE_PAGES) {
            // not every series is translated, an empty answer here is no expired token
            val content = httpHelper.getPage("$baseUrl/series/${urlEncode(id)}/episodes/default$language?page=$page", null, headers)
            val (titles, hasNext) = parseEpisodeTitles(content) ?: break
            result += titles
            if (!hasNext) break
        }
        return result
    }

    fun parseEpisodeTitles(pageContent: String?): Pair<List<EpisodeTitle>, Boolean>? {
        val (numbers, hasNext) = parseEpisodeTable(pageContent) ?: return null
        val names = JsonParser.parseString(pageContent).asJsonObject["data"].asJsonObject["episodes"].asJsonArray.map { it.asJsonObject }
            .associate { episode ->
                fun number(field: String) = episode[field]?.takeIf { !it.isJsonNull }?.asInt
                (number("seasonNumber") to number("number")) to episode["name"]?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
            }
        return numbers.map { EpisodeTitle(it.season, it.episode, listOfNotNull(names[it.season to it.episode]), it.aired) } to hasNext
    }

    /** The episodes of a page and whether another page follows, null if the page is no usable answer. */
    fun parseEpisodeTable(pageContent: String?): Pair<List<EpisodeNumbers>, Boolean>? {
        if (pageContent.isNullOrBlank()) return null
        return try {
            val root = JsonParser.parseString(pageContent).asJsonObject
            val episodes = root["data"].asJsonObject["episodes"].asJsonArray.mapNotNull { element ->
                val episode = element.asJsonObject
                val season = episode["seasonNumber"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 } ?: return@mapNotNull null
                val number = episode["number"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 } ?: return@mapNotNull null
                val aired = episode["aired"]?.takeIf { !it.isJsonNull }?.asString?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                EpisodeNumbers(season, number, episode["absoluteNumber"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 }, aired)
            }
            val hasNext = root["links"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("next")?.let { !it.isJsonNull } ?: false
            episodes to hasNext
        } catch (e: Exception) {
            logger.warn("Error parsing TVDB episodes response: {}", e.message)
            null
        }
    }

    /** The episode numbers of a season (aired order) of a series, also those without a runtime, empty if TVDB doesn't know them. */
    fun episodeNumbers(id: String, season: Int): Set<Int> {
        val jwtToken = getToken() ?: return emptySet()
        val headers = mapOf("Authorization" to "Bearer $jwtToken")
        val url = "$baseUrl/series/${urlEncode(id)}/episodes/default?season=$season&page=0"
        return parseEpisodeNumbers(resetTokenIfEmpty(httpHelper.getPage(url, null, headers)), season)
    }

    fun parseEpisodeNumbers(pageContent: String?, season: Int): Set<Int> {
        if (pageContent.isNullOrBlank()) return emptySet()
        return try {
            JsonParser.parseString(pageContent).asJsonObject["data"].asJsonObject["episodes"].asJsonArray.mapNotNull { element ->
                val episode = element.asJsonObject
                if (episode["seasonNumber"]?.takeIf { !it.isJsonNull }?.asInt != season) return@mapNotNull null
                // like the other parsers, there is no episode 0
                episode["number"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 }
            }.toSet()
        } catch (e: Exception) {
            logger.warn("Error parsing TVDB episodes response: {}", e.message)
            emptySet()
        }
    }

    fun parseEpisodeRuntimes(pageContent: String?, season: Int): Map<Int, Int> {
        if (pageContent.isNullOrBlank()) return emptyMap()
        return try {
            JsonParser.parseString(pageContent).asJsonObject["data"].asJsonObject["episodes"].asJsonArray.mapNotNull { element ->
                val episode = element.asJsonObject
                if (episode["seasonNumber"]?.takeIf { !it.isJsonNull }?.asInt != season) return@mapNotNull null
                val number = episode["number"]?.takeIf { !it.isJsonNull }?.asInt ?: return@mapNotNull null
                val runtime = episode["runtime"]?.takeIf { !it.isJsonNull }?.asInt?.takeIf { it > 0 } ?: return@mapNotNull null
                number to runtime
            }.toMap()
        } catch (e: Exception) {
            logger.warn("Error parsing TVDB episodes response: {}", e.message)
            emptyMap()
        }
    }

    /**
     * Parses the /series/{id}/extended response. Its field names differ from the search
     * response, so they're mapped onto the search shape to reuse the title extraction.
     */
    fun parseSeriesPage(pageContent: String?): MediaItem? {
        if (pageContent.isNullOrBlank()) {
            return null
        }
        return try {
            val jsonRoot = JsonParser.parseString(pageContent)
            if (!jsonRoot.isJsonObject) return null
            val data = jsonRoot.asJsonObject["data"]
            if (data == null || !data.isJsonObject) return null
            val series = data.asJsonObject
            val mapped = JsonObject()
            series["id"]?.let { mapped.add("tvdb_id", it) }
            series["name"]?.let { mapped.add("name", it) }
            mapped.addProperty("type", "series")
            (series["year"] ?: series["firstAired"])?.let { mapped.add("year", it) }
            series["originalLanguage"]?.let { mapped.add("primary_language", it) }
            series["originalCountry"]?.let { mapped.add("country", it) }
            series["aliases"]?.let { mapped.add("aliases", it) }
            series["remoteIds"]?.let { mapped.add("remote_ids", it) }
            series["image"]?.let { mapped.add("image_url", it) }
            officialSeasonCount(series["seasons"])?.let { mapped.addProperty("season_count", it) }
            val translations = series["translations"]
            if (translations != null && translations.isJsonObject) {
                translations.asJsonObject["nameTranslations"]?.let { mapped.add("translations", it) }
            }
            parseMediaObject(mapped)
        } catch (e: Exception) {
            logger.warn("Error parsing TVDB series response: {}", e.message)
            null
        }
    }

    /** The number of the last official season, the specials (season 0), DVD and absolute orders don't count. */
    private fun officialSeasonCount(seasons: JsonElement?): Int? {
        if (seasons == null || !seasons.isJsonArray) return null
        return seasons.asJsonArray.mapNotNull { element ->
            val season = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val isOfficial = season["type"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("type")?.takeIf { !it.isJsonNull }?.asString == "official"
            season["number"]?.takeIf { isOfficial && !it.isJsonNull }?.asInt?.takeIf { it > 0 }
        }.maxOrNull()
    }

    private fun parseMediaObject(jsonMediaObject: JsonObject): MediaItem? {
        val name = if (jsonMediaObject.has("name") && !jsonMediaObject["name"].isJsonNull) jsonMediaObject["name"].asString else null
        val type = if (jsonMediaObject.has("type")) jsonMediaObject["type"].asString else ""
        val year = if (jsonMediaObject.has("year") && !jsonMediaObject["year"].isJsonNull) {
            val yearStr = jsonMediaObject["year"].asString
            yearStr.substringBefore("-").toIntOrNull()
        } else null

        val seasonCount = if (jsonMediaObject.has("season_count")) {
            jsonMediaObject["season_count"].asInt
        } else null

        if (name == null) return null
        val titleToUse = extractTitle(jsonMediaObject, name)
        val mediaItem = MediaItem(titleToUse, name, year, determineMediaType(type))
        mediaItem.aliases = parseAliases(jsonMediaObject)
        mediaItem.imdbId = parseImdbId(jsonMediaObject)
        mediaItem.originalLanguage = OriginalLanguage.code(jsonMediaObject["primary_language"]?.takeIf { it.isJsonPrimitive }?.asString)
        mediaItem.posterUrl = (jsonMediaObject["image_url"] ?: jsonMediaObject["thumbnail"])?.takeIf { !it.isJsonNull }?.asString
            ?.takeIf { it.isNotBlank() }
        if (seasonCount != null) {
            mediaItem.seasonCount = seasonCount
        }
        if (jsonMediaObject.has("tvdb_id")) {
            mediaItem.id = "{tvdb-${jsonMediaObject["tvdb_id"].asString}}"
        }
        return mediaItem
    }

    /**
     * The aliases are the other names a series is known under. The search finds a series under them, but the title used
     * is the translated one ("Jigoku Shoujo" is found as "地獄少女", whose title becomes "Hell Girl"), so they have to be
     * kept for the query to match the result.
     */
    private fun parseAliases(jsonMediaObject: JsonObject): List<String>? {
        val aliases = jsonMediaObject["aliases"]?.takeIf { it.isJsonArray } ?: return null
        return aliases.asJsonArray.mapNotNull { alias ->
            val name = if (alias.isJsonObject) alias.asJsonObject["name"] else alias
            name?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
        }.takeIf { it.isNotEmpty() }
    }

    private fun parseImdbId(jsonMediaObject: JsonObject): String? {
        val remoteIds = jsonMediaObject["remote_ids"]?.takeIf { it.isJsonArray } ?: return null
        return remoteIds.asJsonArray.mapNotNull { it.takeIf { element -> element.isJsonObject }?.asJsonObject }
            .firstOrNull { it["sourceName"]?.takeIf { name -> !name.isJsonNull }?.asString == "IMDB" }
            ?.get("id")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.startsWith("tt") }
    }

    private fun isOriginallyGerman(jsonMediaObject: JsonObject): Boolean {
        val germanLangCodes = setOf("deu", "ger", "de", "german", "deutsch")
        val germanCountryCodes = setOf("deu", "de", "ger", "deutschland", "germany", "aut", "at", "austria", "che", "ch", "switzerland")

        for (key in listOf("primary_language", "primaryLanguage", "original_language", "originalLanguage", "language")) {
            if (jsonMediaObject.has(key) && !jsonMediaObject[key].isJsonNull) {
                val lang = jsonMediaObject[key].asString.trim().lowercase(Locale.getDefault())
                if (lang in germanLangCodes) return true
            }
        }

        for (key in listOf("primary_country", "primaryCountry", "country", "original_country", "originalCountry")) {
            if (jsonMediaObject.has(key) && !jsonMediaObject[key].isJsonNull) {
                val country = jsonMediaObject[key].asString.trim().lowercase(Locale.getDefault())
                if (country in germanCountryCodes) return true
            }
        }

        return false
    }

    private fun extractTitle(jsonMediaObject: JsonObject, primaryName: String): String {
        if (isOriginallyGerman(jsonMediaObject)) {
            val germanName = extractGermanName(jsonMediaObject, primaryName)
            if (!germanName.isNullOrBlank()) {
                return germanName
            }
        }
        return extractEnglishOrSecondaryName(jsonMediaObject, primaryName)
    }

    private fun extractGermanName(jsonMediaObject: JsonObject, primaryName: String): String? {
        val germanLangKeys = listOf("deu", "de", "ger", "german", "deutsch")

        // If translations contains German
        if (jsonMediaObject.has("translations") && !jsonMediaObject["translations"].isJsonNull) {
            val translations = jsonMediaObject["translations"]
            if (translations.isJsonObject) {
                val transObj = translations.asJsonObject
                for (lang in germanLangKeys) {
                    if (transObj.has(lang) && !transObj[lang].isJsonNull) {
                        val candidate = if (transObj[lang].isJsonObject) {
                            transObj[lang].asJsonObject.get("name")?.asString
                        } else {
                            transObj[lang].asString
                        }
                        if (!candidate.isNullOrBlank()) return candidate
                    }
                }
            } else if (translations.isJsonArray) {
                val transArr = translations.asJsonArray
                for (item in transArr) {
                    if (item.isJsonObject) {
                        val itemObj = item.asJsonObject
                        val lang = itemObj.get("language")?.asString?.lowercase(Locale.getDefault())
                        if (lang in germanLangKeys && itemObj.has("name") && !itemObj["name"].isJsonNull) {
                            val candidate = itemObj["name"].asString
                            if (candidate.isNotBlank()) return candidate
                        }
                    }
                }
            }
        }

        // If primaryName itself is non-empty, use primaryName
        if (primaryName.isNotBlank()) {
            return primaryName
        }

        return null
    }

    private fun extractEnglishOrSecondaryName(jsonMediaObject: JsonObject, primaryName: String): String {
        for (key in listOf("secondary_name", "secondaryName", "secondaryTitle", "name_translated", "english_name")) {
            if (jsonMediaObject.has(key) && !jsonMediaObject[key].isJsonNull) {
                val candidate = jsonMediaObject[key].asString
                if (candidate.isNotBlank()) return candidate
            }
        }

        if (jsonMediaObject.has("translations") && !jsonMediaObject["translations"].isJsonNull) {
            val translations = jsonMediaObject["translations"]
            if (translations.isJsonObject) {
                val transObj = translations.asJsonObject
                for (lang in listOf("eng", "en", "english", "usa", "gbr")) {
                    if (transObj.has(lang) && !transObj[lang].isJsonNull) {
                        val candidate = if (transObj[lang].isJsonObject) {
                            transObj[lang].asJsonObject.get("name")?.asString
                        } else {
                            transObj[lang].asString
                        }
                        if (!candidate.isNullOrBlank()) return candidate
                    }
                }
            } else if (translations.isJsonArray) {
                val transArr = translations.asJsonArray
                for (item in transArr) {
                    if (item.isJsonObject) {
                        val itemObj = item.asJsonObject
                        val lang = itemObj.get("language")?.asString
                        if (lang in listOf("eng", "en", "english") && itemObj.has("name") && !itemObj["name"].isJsonNull) {
                            val candidate = itemObj["name"].asString
                            if (candidate.isNotBlank()) return candidate
                        }
                    }
                }
            }
        }

        val isPrimaryAscii = primaryName.all { it.code in 32..126 }
        if (!isPrimaryAscii && jsonMediaObject.has("aliases") && !jsonMediaObject["aliases"].isJsonNull) {
            val aliases = jsonMediaObject["aliases"]
            if (aliases.isJsonArray) {
                for (alias in aliases.asJsonArray) {
                    val aliasStr = if (alias.isJsonObject) alias.asJsonObject.get("name")?.asString ?: "" else alias.asString
                    if (aliasStr.isNotBlank() && aliasStr.all { it.code in 32..126 }) {
                        return aliasStr
                    }
                }
            }
        }

        return primaryName
    }

    private fun determineMediaType(typeString: String): MediaType {
        val type = typeString.lowercase(Locale.getDefault())
        return when {
            type.contains("movie") -> MediaType.Movie
            type.contains("series") || type.contains("show") || type.contains("tv") -> MediaType.Series
            else -> MediaType.Other
        }
    }

    private companion object {
        const val MAX_LOGIN_PAUSE_MINUTES = 30L
        const val MAX_EPISODE_PAGES = 20
    }
}
