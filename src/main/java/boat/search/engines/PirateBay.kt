package boat.search.engines

import boat.core.HttpUser
import boat.search.SearchHit
import boat.core.Formatting
import boat.releases.ReleaseNames
import boat.search.TorrentSearchEngine
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import org.springframework.stereotype.Component
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Consumer

@Component
class PirateBay internal constructor(httpHelper: HttpHelper) : HttpUser(httpHelper), TorrentSearchEngine {

    companion object {
        private val logger by LoggerDelegate()
    }

    override fun searchTorrents(searchName: String): List<SearchHit> {
        val resultString = httpHelper.getPageWithCookies(buildSearchUrl(searchName), "lw=s", HttpHelper.SHORT_TIMEOUT)
        val torrentList = CopyOnWriteArrayList(
            parseTorrentsOnResultPage(resultString, searchName)
        )

        return torrentList
    }

    private fun buildSearchUrl(searchName: String): String {
        return String.format("%s/q.php?q=%s&cat=", baseUrl, URLEncoder.encode(searchName, StandardCharsets.UTF_8))
    }

    override fun getBaseUrl(): String {
        return "https://apibay.org"
    }

    private fun parseTorrentsOnResultPage(pageContent: String, searchName: String): List<SearchHit> {
        val torrentList = ArrayList<SearchHit>()
        try {
            val jsonRoot = JsonParser.parseString(pageContent)
            if (jsonRoot.isJsonArray) {
                val listOfTorrents = jsonRoot.asJsonArray
                listOfTorrents.forEach(Consumer { jsonElement: JsonElement ->
                    val jsonObject = jsonElement.asJsonObject
                    val name = jsonObject["name"].asString
                    val size = jsonObject["size"].asLong
                    torrentList.add(
                        SearchHit(
                            source = toString(),
                            name = name,
                            magnetUri = ReleaseNames.buildMagnetUriFromHash(jsonObject["info_hash"].asString, name),
                            seeder = jsonObject["seeders"].asInt,
                            leecher = jsonObject["leechers"].asInt,
                            isVerified = "vip" == jsonObject["status"].asString,
                            sizeInMB = (size / 1024.0f / 1024.0f).toDouble(),
                            size = Formatting.humanReadableByteCountBinary(size),
                        )
                    )
                })
            }
        } catch (e: JsonSyntaxException) {
            logger.error("[{}] couldn't extract torrent: {} ", this, e.stackTrace)
        } catch (e: IllegalStateException) {
            logger.error("[{}] couldn't extract torrent: {} ", this, e.stackTrace)
        }
        return torrentList
    }

    override fun toString(): String {
        return "P"
    }
}