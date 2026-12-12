package boat.search.engines

import boat.core.BoatSettings
import boat.core.HttpUser
import boat.search.SearchHit
import boat.core.Formatting
import boat.releases.ReleaseNames
import boat.search.TorrentSearchEngine
import boat.core.HttpHelper
import org.springframework.stereotype.Component
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.*

@Component
class TorrentsCSV internal constructor(httpHelper: HttpHelper, private val settings: BoatSettings = BoatSettings()) : HttpUser(httpHelper), TorrentSearchEngine {

    override fun searchTorrents(searchName: String): List<SearchHit> {
        // the search needs at least 3 characters
        if (searchName.trim { it <= ' ' }.length < 3) {
            return emptyList()
        }
        // 25 results per page, the answer says where the next page starts
        var after: String? = null
        return SearchPaging.collect(settings.searchMaxResultsPerEngine) { page ->
            if (page > 1 && after == null) return@collect emptyList()
            val resultString = httpHelper.getPage(buildSearchUrl(searchName, after))
            after = nextPageStart(resultString)
            parseTorrentsOnResultPage(resultString, searchName)
        }
    }

    private fun buildSearchUrl(searchName: String, after: String?): String {
        val url = String.format(
            "%s/service/search?size=100&q=%s", baseUrl,
            URLEncoder.encode(searchName.trim { it <= ' ' }, StandardCharsets.UTF_8)
        )
        return if (after == null) url else url + "&after=" + URLEncoder.encode(after, StandardCharsets.UTF_8)
    }

    private fun nextPageStart(pageContent: String): String? = try {
        JsonParser.parseString(pageContent).asJsonObject["next"]?.takeIf { !it.isJsonNull }?.asString
    } catch (exception: Exception) {
        null
    }

    override fun getBaseUrl(): String {
        return "https://torrents-csv.com"
    }

    private fun parseTorrentsOnResultPage(pageContent: String, searchName: String): List<SearchHit> {
        val torrentList = ArrayList<SearchHit>()
        try {
            val jsonRoot = JsonParser.parseString(pageContent)
            if (jsonRoot == null || !jsonRoot.isJsonObject) {
                return torrentList
            }
            val results = jsonRoot.asJsonObject["torrents"] ?: return torrentList
            torrentList += SearchHits.parseEach(this, results.asJsonArray) { jsonTorrentElement: JsonElement ->
                val jsonTorrent = jsonTorrentElement.asJsonObject
                val name = jsonTorrent["name"].asString
                val sizeInBytes = jsonTorrent["size_bytes"].asLong
                SearchHit(
                    source = toString(),
                    name = name,
                    magnetUri = ReleaseNames.buildMagnetUriFromHash(jsonTorrent["infohash"].asString.lowercase(Locale.getDefault()), name),
                    seeder = jsonTorrent["seeders"]?.takeIf { !it.isJsonNull }?.asInt ?: 0,
                    leecher = jsonTorrent["leechers"]?.takeIf { !it.isJsonNull }?.asInt ?: 0,
                    size = Formatting.humanReadableByteCountBinary(sizeInBytes),
                    sizeInMB = (sizeInBytes / 1024.0f / 1024.0f).toDouble(),
                    date = Date(jsonTorrent["created_unix"].asLong * 1000),
                )
            }
        } catch (exception: Exception) {
            SearchHits.logUnreadablePage(this, pageContent, exception)
        }
        return torrentList
    }

    override fun toString(): String {
        return "TC"
    }
}
