package boat.torrent.searchEngines

import boat.torrent.HttpUser
import boat.torrent.SearchHit
import boat.torrent.Formatting
import boat.torrent.ReleaseNames
import boat.torrent.TorrentSearchEngine
import boat.utilities.HttpHelper
import org.springframework.stereotype.Component
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Uses the API of the site, which only lists the torrents of an IMDb id, there is no search by name. */
@Component
class EZTV internal constructor(httpHelper: HttpHelper) : HttpUser(httpHelper), TorrentSearchEngine {

    companion object {
        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 10
        // "S02", "S02E05" or "Season 2"
        private val seasonPattern = Regex("\\b(?:S|Season )(\\d{1,3})(?:E(\\d{1,4}))?\\b", RegexOption.IGNORE_CASE)
    }

    override fun searchTorrents(searchName: String): List<SearchHit> = emptyList()

    override fun searchTorrents(searchName: String, imdbId: String?): List<SearchHit> {
        val id = imdbId?.removePrefix("tt")?.trimStart('0')?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: return emptyList()
        val wanted = seasonPattern.find(searchName)
        val season = wanted?.groupValues?.get(1)?.toIntOrNull()
        val episode = wanted?.groupValues?.get(2)?.toIntOrNull()
        val hits = mutableListOf<JsonObject>()
        for (page in 1..MAX_PAGES) {
            val pageHits = fetch("imdb_id=${imdbId.removePrefix("tt")}&limit=$PAGE_SIZE&page=$page")
            // for an id it doesn't know the site may answer with other torrents
            val matching = pageHits.filter { it.text("imdb_id")?.trimStart('0') == id }
            hits += matching
            if (pageHits.size < PAGE_SIZE || matching.isEmpty()) break
        }
        val selected = hits.filter { hit ->
            (season == null || hit.text("season")?.toIntOrNull() == season) &&
                (episode == null || hit.text("episode")?.toIntOrNull() == episode)
        }
        return SearchHits.parseEach(this, selected) { hit -> parse(hit) }
    }

    override fun isAvailable(): Boolean = fetch("limit=1").isNotEmpty()

    private fun fetch(query: String): List<JsonObject> {
        val json = httpHelper.getPage("$baseUrl/api/get-torrents?$query")
        if (json.isBlank()) return emptyList()
        return try {
            JsonParser.parseString(json).asJsonObject["torrents"]?.asJsonArray?.map { it.asJsonObject } ?: emptyList()
        } catch (exception: Exception) {
            SearchHits.logUnreadablePage(this, json, exception)
            emptyList()
        }
    }

    private fun JsonObject.text(field: String): String? = get(field)?.takeIf { !it.isJsonNull }?.asString

    private fun parse(hit: JsonObject): SearchHit {
        val torrent = SearchHit(toString())
        torrent.name = hit["title"].asString.replace("(?i)\\s*\\[?eztvx?(\\.to)?]?\\s*$".toRegex(), "").trim()
        torrent.magnetUri = hit.text("magnet_url") ?: ReleaseNames.buildMagnetUriFromHash(hit["hash"].asString, torrent.name)
        val sizeInBytes = hit.text("size_bytes")?.toLongOrNull() ?: 0L
        torrent.size = Formatting.humanReadableByteCountBinary(sizeInBytes)
        torrent.sizeInMB = sizeInBytes / 1024.0 / 1024.0
        torrent.seeder = hit.text("seeds")?.toIntOrNull() ?: 0
        torrent.leecher = hit.text("peers")?.toIntOrNull() ?: 0
        return torrent
    }

    override fun getBaseUrl(): String {
        return "https://eztvx.to"
    }

    override fun toString(): String {
        return "E"
    }
}
