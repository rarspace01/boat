package boat.torrent.searchEngines

import boat.config.BoatSettings
import boat.torrent.HttpUser
import boat.torrent.SearchHit
import boat.torrent.ReleaseNames
import boat.torrent.TorrentSearchEngine
import boat.utilities.HttpHelper
import org.springframework.stereotype.Component
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.*
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

@Component
class YTS internal constructor(httpHelper: HttpHelper, private val settings: BoatSettings = BoatSettings()) : HttpUser(httpHelper), TorrentSearchEngine {

    override fun searchTorrents(searchName: String): List<SearchHit> {
        return SearchPaging.collect(settings.searchMaxResultsPerEngine) { page -> parseTorrentsOnResultPage(httpHelper.getPage(buildSearchUrl(searchName, page)), searchName) }
    }

    private fun buildSearchUrl(searchName: String, page: Int): String {
        return String.format(
                "%s/api/v2/list_movies.json?limit=50&page=%d&query_term=%s&sort_by=seeds",
                baseUrl,
                page,
                URLEncoder.encode(searchName, StandardCharsets.UTF_8)
        )
    }

    override fun getBaseUrl(): String {
        return "https://movies-api.accel.li"
    }

    private fun parseTorrentsOnResultPage(pageContent: String, searchName: String): List<SearchHit> {
        val torrentList = ArrayList<SearchHit>()
        try {
            val jsonRoot = JsonParser.parseString(pageContent)
            if (jsonRoot == null || !jsonRoot.isJsonObject) {
                return torrentList
            }
            val data = jsonRoot.asJsonObject["data"] ?: return torrentList
            val results = data.asJsonObject["movies"] ?: return torrentList
            val jsonArray = results.asJsonArray
            torrentList += SearchHits.parseEach(this, jsonArray) { jsonTorrentElement: JsonElement ->
                val tempTorrent = SearchHit(toString())
                val jsonTorrent = jsonTorrentElement.asJsonObject
                tempTorrent.name = jsonTorrent["title"].asString + " " + jsonTorrent["year"].asInt
                val bestTorrentSource = retrieveBestTorrent(jsonTorrent["torrents"].asJsonArray)
                tempTorrent.isVerified = true
                tempTorrent.magnetUri = ReleaseNames.buildMagnetUriFromHash(bestTorrentSource!!["hash"].asString.lowercase(Locale.getDefault()), tempTorrent.name)
                tempTorrent.seeder = bestTorrentSource["seeds"].asInt
                tempTorrent.leecher = bestTorrentSource["peers"].asInt
                tempTorrent.size = bestTorrentSource["size"].asString
                tempTorrent.sizeInMB = (bestTorrentSource["size_bytes"].asLong / 1024.0f / 1024.0f).toDouble()
                tempTorrent.date = Date(bestTorrentSource["date_uploaded_unix"].asLong * 1000)
                tempTorrent
            }
        } catch (exception: Exception) {
            SearchHits.logUnreadablePage(this, pageContent, exception)
        }
        return torrentList
    }

    private fun retrieveBestTorrent(torrentElements: JsonArray): JsonObject? {
        val bestTorrent = AtomicReference<JsonObject?>()
        torrentElements.forEach(Consumer { torrentElement: JsonElement ->
            if (bestTorrent.get() == null || bestTorrent.get()!!["size_bytes"].asLong < torrentElement
                            .asJsonObject["size_bytes"].asLong
            ) {
                bestTorrent.set(torrentElement.asJsonObject)
            }
        })
        return bestTorrent.get()
    }

    override fun toString(): String {
        return "Y"
    }
}
