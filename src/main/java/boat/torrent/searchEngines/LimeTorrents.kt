package boat.torrent.searchEngines

import boat.torrent.HttpUser
import boat.torrent.SearchHit
import boat.torrent.Formatting
import boat.torrent.ReleaseNames
import boat.torrent.TorrentSearchEngine
import boat.utilities.HttpHelper
import boat.utilities.LoggerDelegate
import org.springframework.stereotype.Component
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.function.Consumer

@Component
class LimeTorrents internal constructor(httpHelper: HttpHelper) : HttpUser(httpHelper), TorrentSearchEngine {

    companion object {
        private val hashInTorrentLinkPattern = Regex("/torrent/([A-Fa-f0-9]{40})")
        private val logger by LoggerDelegate()
    }

    override fun searchTorrents(searchName: String): List<SearchHit> {
        // only the first page (the best seeded torrents), the site is too slow to read further ones
        return parseTorrentsOnResultPage(httpHelper.getPage(buildSearchUrl(searchName)), searchName)
    }

    private fun buildSearchUrl(searchName: String): String {
        val encodedSearch = URLEncoder.encode(searchName, StandardCharsets.UTF_8)
        return String.format("%s/search/all/%s/seeds/1/", baseUrl, encodedSearch)
    }

    override fun getBaseUrl(): String {
        return "https://limetorrents.fun"
    }

    private fun parseTorrentsOnResultPage(pageContent: String, searchName: String): List<SearchHit> {
        val torrentList = ArrayList<SearchHit>()
        val doc = Jsoup.parse(pageContent)
        val torrentListOnPage = doc.select(".table2 tr:has(td)")
        if (torrentListOnPage.isEmpty()) {
            return torrentList
        }
        torrentListOnPage.forEach(Consumer { torrentElement: Element ->
            val tempTorrent = SearchHit(toString())
            tempTorrent.name = torrentElement.getElementsByClass("tt-name").first()?.text() ?: ""
            // the link to the torrent file holds the hash: http://itorrents.net/torrent/<hash>.torrent?title=...
            val torrentHash = torrentElement.getElementsByClass("tt-name").first()
                ?.getElementsByAttributeValueContaining("href", "itorrents")?.first()?.attr("href")
                ?.let { hashInTorrentLinkPattern.find(it)?.groupValues?.get(1) }
            tempTorrent.magnetUri = if (torrentHash != null) ReleaseNames.buildMagnetUriFromHash(torrentHash.lowercase(), tempTorrent.name) else ""
            try {
                tempTorrent.seeder = torrentElement.getElementsByClass("tdseed").first()!!.text().replace("[,.]".toRegex(), "").toInt()
                tempTorrent.leecher = torrentElement.getElementsByClass("tdleech").first()!!.text().replace("[,.]".toRegex(), "").toInt()
                tempTorrent.sizeInMB = ReleaseNames.extractTorrentSizeFromString(torrentElement.getElementsByClass("tdnormal")[1].text())
                tempTorrent.size = Formatting.humanReadableByteCountBinary((tempTorrent.sizeInMB * 1024.0 * 1024.0).toLong())
            } catch (exception: Exception) {
                logger.error("parsing exception", exception)
            }
            torrentList.add(tempTorrent)
        })
        return torrentList
    }

    override fun toString(): String {
        return "LiT"
    }
}